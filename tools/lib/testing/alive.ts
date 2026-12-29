import { isErrno } from "../../gate/src/lib/handled-error.ts";

/** Whether the process still exists. Only "no such process" says that it is gone. */
export function alive(pid: number): boolean {
  try {
    process.kill(pid, 0);
    return true;
  } catch (err) {
    if (isErrno(err, "ESRCH")) return false;
    throw err;
  }
}
