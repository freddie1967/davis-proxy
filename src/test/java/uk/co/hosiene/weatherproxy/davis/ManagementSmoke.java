// SPDX-FileCopyrightText: 2026 Niall Malpeli-Hosiene
// SPDX-License-Identifier: GPL-3.0-only
package uk.co.hosiene.weatherproxy.davis;

import java.net.URI;
import java.net.http.*;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.util.*;
import java.util.regex.Pattern;

/** Standalone integration test; can also run through the JUnit wrapper. No station required. */
final class ManagementSmoke {
    private static final String TOKEN = "0123456789abcdef0123456789abcdef0123456789abcdef0123456789abcdef";
    private static final String AUTH = "Basic " + Base64.getEncoder().encodeToString(("admin:" + TOKEN).getBytes(StandardCharsets.US_ASCII));
    private static final HttpClient HTTP = HttpClient.newHttpClient();
    private static void check(boolean ok, String message) { if (!ok) throw new AssertionError(message); }
    private static HttpResponse<String> get(String url, boolean auth) throws Exception {
        var request = HttpRequest.newBuilder(URI.create(url));
        if (auth) request.header("Authorization", AUTH);
        return HTTP.send(request.GET().build(), HttpResponse.BodyHandlers.ofString());
    }
    private static HttpResponse<String> post(String root, String body, boolean origin) throws Exception {
        var b = HttpRequest.newBuilder(URI.create(root + "/api/config"))
                .header("Authorization", AUTH).header("Content-Type", "application/x-www-form-urlencoded")
                .header("X-Davis-Config","1");
        if (origin) b.header("Origin", root);
        return HTTP.send(b.POST(HttpRequest.BodyPublishers.ofString(body)).build(), HttpResponse.BodyHandlers.ofString());
    }
    public static void main(String[] args) throws Exception {
        Path dir = Files.createTempDirectory("davis-web-test");
        try { run(dir); System.out.println("Management integration checks passed."); }
        finally { try (var files=Files.walk(dir)) { for (Path f:files.sorted(Comparator.reverseOrder()).toList()) Files.deleteIfExists(f); } }
    }
    static void run(Path dir) throws Exception {
        Path path=dir.resolve("proxy.properties"),token=dir.resolve("web-token");
        String original = "# Preserve this in backup\nserial.port=/dev/fake\nunknown.setting=retained\ntcp.max-clients=5\n";
        Files.writeString(path,original);
        check(!WebConfig.load(path).enabled(), "legacy config upgrade retains disabled management");
        Path fresh=dir.resolve("fresh.properties");
        Files.writeString(fresh,"serial.port=/dev/fake\nweb.enabled=true\nweb.edit-enabled=true\n");
        WebConfig defaults=WebConfig.load(fresh);
        check(defaults.enabled() && defaults.edit() && defaults.port()==8088,"first install dashboard and editor");
        Config freshConfig=Config.load(fresh);
        WeatherStore freshStore=new WeatherStore();
        String generated;
        try (ProxyServer proxy=new ProxyServer(new Config(freshConfig.serialPort(),freshConfig.baud(),"127.0.0.1",0,5,
                freshConfig.loop2(),freshConfig.loopBatch(),freshConfig.archiveEnabled(),freshConfig.archiveRefreshSeconds(),
                freshConfig.loop1AgeSeconds(),freshConfig.loop2AgeSeconds(),freshConfig.packetIntervalMs(),freshConfig.clockSync(),freshConfig.archiveCache()),freshStore);
             ManagementServer ui=new ManagementServer(new WebConfig(true,0,true,token),freshConfig,freshStore,proxy,fresh)) {
            // Initial startup creates the token with no prior manual provisioning.
            ui.start();
            generated=Files.readString(token).strip();
            check(generated.matches("[a-f0-9]{64}"),"private random initial password");
            if (Files.getFileStore(dir).supportsFileAttributeView("posix"))
                check(Files.getPosixFilePermissions(token).equals(java.nio.file.attribute.PosixFilePermissions.fromString("rw-------")),"private token mode");
            String url="http://127.0.0.1:"+ui.port()+"/api/status";
            var header="Basic "+Base64.getEncoder().encodeToString(("admin:"+generated).getBytes(StandardCharsets.US_ASCII));
            var r=HTTP.send(HttpRequest.newBuilder(URI.create(url)).header("Authorization",header).GET().build(),HttpResponse.BodyHandlers.ofString());
            check(r.statusCode()==200,"first-start generated password authenticates");
            check(get(url,false).statusCode()==401,"first-start management requires authentication");
            try (ManagementServer restarted=new ManagementServer(new WebConfig(true,0,true,token),freshConfig,freshStore,proxy,fresh)) {
                restarted.start();
                String nextUrl="http://127.0.0.1:"+restarted.port()+"/api/status";
                check(HTTP.send(HttpRequest.newBuilder(URI.create(nextUrl)).header("Authorization",header).GET().build(),HttpResponse.BodyHandlers.ofString()).statusCode()==200,"previous password authenticates after restart");
                check(Files.readString(token).strip().equals(generated),"password preserved across restart");
            }
        }
        Files.delete(token);
        Files.writeString(token,TOKEN);
        Config config=Config.load(path);
        WeatherStore store=new WeatherStore();
        try(ProxyServer proxy=new ProxyServer(new Config(config.serialPort(),config.baud(),"127.0.0.1",0,5,
                config.loop2(),config.loopBatch(),config.archiveEnabled(),config.archiveRefreshSeconds(),
                config.loop1AgeSeconds(),config.loop2AgeSeconds(),config.packetIntervalMs(),config.clockSync(),config.archiveCache()),store);
            ManagementServer web=new ManagementServer(new WebConfig(true,0,true,token),config,store,proxy,path)) {
            web.start();
            String root="http://127.0.0.1:"+web.port();
            check(get(root+"/api/status",false).statusCode()==401,"unauthenticated access");
            var status=get(root+"/api/status",true);
            check(status.statusCode()==200&&status.body().contains("\"archiveCapacity\":2560")&&status.body().contains("\"ready\":false"),"status JSON");
            check(!status.body().contains(TOKEN),"token leak");
            check(get(root+"/",true).body().contains("Station overview"),"dashboard");
            check(get(root+"/app.js",true).statusCode()==200,"dashboard JS");
            var get=get(root+"/api/config",true);
            check(get.statusCode()==200&&get.body().contains("\"tcp.max-clients\":\"5\""),"config read");
            var match=Pattern.compile("\"revision\":\"([a-f0-9]{64})\"").matcher(get.body());
            check(match.find(),"revision present");
            String revision=match.group(1);
            check(post(root,"revision="+revision+"&tcp.max-clients=4",false).statusCode()==403,"CSRF");
            check(post(root,"revision="+revision+"&tcp.max-clients=6",true).statusCode()==400,"range validation");
            check(post(root,"revision="+revision+"&web.token-file=bad",true).statusCode()==400,"path editing blocked");
            check(Files.readString(path).equals(original),"rejected writes unchanged");
            check(post(root,"revision="+revision+"&tcp.max-clients=4",true).statusCode()==200,"successful save");
            check(Config.load(path).maxClients()==4,"persisted setting");
            check(config.maxClients()==5,"running setting unchanged");
            check(Files.readString(path).contains("unknown.setting=retained"),"unknown preserved");
            check(Files.readString(dir.resolve("proxy.properties.bak")).equals(original),"original backup");
            check(post(root,"revision="+revision+"&tcp.max-clients=3",true).statusCode()==409,"stale revision");
            try(ManagementServer readOnly=new ManagementServer(new WebConfig(true,0,false,token),config,store,proxy,path)){
                readOnly.start();
                String other="http://127.0.0.1:"+readOnly.port();
                check(post(other,"revision="+revision+"&tcp.max-clients=3",true).statusCode()==403,"read only");
            }
        }
    }
}
