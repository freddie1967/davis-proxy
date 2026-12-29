// SPDX-FileCopyrightText: 2026 Niall Malpeli-Hosiene
// SPDX-License-Identifier: GPL-3.0-only

package uk.co.hosiene.weatherproxy.davis;

import com.fazecast.jSerialComm.SerialPort;
import java.io.IOException;
import java.io.InterruptedIOException;
import java.time.Duration;

/** Owned exclusively by the station worker. read() must be non-blocking. */
interface Transport extends AutoCloseable {
    int read(byte[] target, int offset, int count) throws IOException;
    void write(byte[] source) throws IOException;
    void purge() throws IOException;
    @Override void close();

    static void sleep(long millis) throws InterruptedIOException {
        try { Thread.sleep(millis); }
        catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new InterruptedIOException("Interrupted");
        }
    }

    static Transport openSerial(Config config) throws IOException {
        SerialPort serial = SerialPort.getCommPort(config.serialPort());
        if (!serial.setComPortParameters(config.baud(), 8, SerialPort.ONE_STOP_BIT, SerialPort.NO_PARITY)
                || !serial.setFlowControl(SerialPort.FLOW_CONTROL_DISABLED)
                || !serial.setComPortTimeouts(SerialPort.TIMEOUT_NONBLOCKING, 0, 0)
                || !serial.openPort()) {
            serial.closePort();
            throw new IOException("Cannot configure/open serial port " + config.serialPort());
        }
        return new Transport() {
            @Override public int read(byte[] target, int offset, int count) throws IOException {
                int n = serial.readBytes(target, count, offset);
                if (n < 0) throw new IOException("Serial read failed");
                return n;
            }
            @Override public void write(byte[] source) throws IOException {
                long deadline = System.nanoTime() + Duration.ofSeconds(3).toNanos();
                int offset = 0;
                while (offset < source.length) {
                    if (Thread.currentThread().isInterrupted() || System.nanoTime() >= deadline)
                        throw new IOException("Serial write timed out or interrupted");
                    int n = serial.writeBytes(source, source.length - offset, offset);
                    if (n < 0) throw new IOException("Serial write failed");
                    offset += n;
                    if (n == 0) sleep(5);
                }
            }
            @Override public void purge() throws IOException {
                if (!serial.flushIOBuffers()) throw new IOException("Serial buffer purge failed");
            }
            @Override public void close() { serial.closePort(); }
        };
    }
}
