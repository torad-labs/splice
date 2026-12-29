import { Database, SQLiteError } from "bun:sqlite";
import { existsSync, readFileSync } from "node:fs";

/** When a process started, so a recorded pid is never confused with a later process that got the same number.
 *  Empty when the process is gone. */
function birthOf(pid: number): string {
  if (process.platform === "linux") {
    const stat = `/proc/${pid}/stat`;
    // Field 22 of proc(5), counted from the ")" that ends the command name, which may hold spaces itself.
    return existsSync(stat) ? readFileSync(stat, "utf8").split(")").at(-1)!.split(" ")[20]! : "";
  }
  return Bun.spawnSync(["ps", "-o", "lstart=", "-p", String(pid)]).stdout.toString().trim();
}

/**
 * The one replay that may use the oracle's fixed ports. It holds an exclusive SQLite lock on a file that every replay
 * on this machine opens. The operating system drops that lock when the holder closes the file or dies, so no run ever
 * has to decide whether another run's lock is stale. The file also names the daemon the holder started: a run that was
 * killed leaves that row behind, and the next holder stops exactly that process.
 */
export class ReplayRun implements Disposable {
  private constructor(private readonly db: Database) {}

  /** The claim, or null while another run holds it. */
  static claim(path: string): ReplayRun | null {
    const db = new Database(path);
    try {
      // One statement per call: exec goes on past a failed statement and reports only the last error, so a lock refused at
      // BEGIN and freed a moment later came out as "cannot commit - no transaction is active".
      db.exec("PRAGMA locking_mode = EXCLUSIVE");
      db.exec("BEGIN EXCLUSIVE");
      db.exec("CREATE TABLE IF NOT EXISTS daemon (pid INTEGER, birth TEXT)");
      db.exec("COMMIT");
      return new ReplayRun(db);
    } catch (err) {
      db.close();
      if (err instanceof SQLiteError && err.code === "SQLITE_BUSY") return null;
      throw err;
    }
  }

  /** Records the daemon this run started. */
  started(pid: number): void {
    this.db.run("DELETE FROM daemon");
    this.db.run("INSERT INTO daemon VALUES (?, ?)", [pid, birthOf(pid)]);
  }

  /** The pid of a daemon that an interrupted run started and that still runs. */
  leaked(): number | null {
    const row = this.db.query<{ pid: number; birth: string }, []>("SELECT pid, birth FROM daemon").get();
    return row !== null && row.birth !== "" && birthOf(row.pid) === row.birth ? row.pid : null;
  }

  [Symbol.dispose](): void {
    this.db.close();
  }
}
