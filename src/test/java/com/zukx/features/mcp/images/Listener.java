package com.zukx.features.mcp.images;

import java.io.IOException;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * A bare TCP port that stands for something internal. It counts connections: a refusal that only
 * happens after connecting (a certificate that does not match, say) is not a refusal.
 */
final class Listener implements AutoCloseable {
  private final ServerSocket socket;
  private final AtomicInteger connections = new AtomicInteger();

  Listener(String address) throws IOException {
    socket = new ServerSocket(0, 50, InetAddress.getByName(address));
    Thread.ofVirtual()
        .start(
            () -> {
              while (!socket.isClosed()) {
                try {
                  var accepted = socket.accept();
                  connections.incrementAndGet();
                  accepted.close();
                } catch (IOException closed) {
                  return;
                }
              }
            });
  }

  int port() {
    return socket.getLocalPort();
  }

  /** Waits briefly, since a connection is counted on another thread. */
  int connections() throws InterruptedException {
    Thread.sleep(200);
    return connections.get();
  }

  @Override
  public void close() throws IOException {
    socket.close();
  }
}
