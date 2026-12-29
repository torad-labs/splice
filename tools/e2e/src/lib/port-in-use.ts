import net from "node:net";

/** True when something already listens on this loopback port. */
export function portInUse(port: number): Promise<boolean> {
  return new Promise((res) => {
    const sock = new net.Socket();
    sock.setTimeout(400);
    sock.once("connect", () => {
      sock.destroy();
      res(true);
    });
    sock.once("timeout", () => {
      sock.destroy();
      res(false);
    });
    sock.once("error", () => res(false));
    sock.connect(port, "127.0.0.1");
  });
}
