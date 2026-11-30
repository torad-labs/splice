import { beforeEach, describe, expect, test } from "bun:test";
import {
  clearHandledErrorsForTest,
  errorCode,
  errorMessage,
  handledErrorCount,
  isErrno,
  logHandledError,
  recentHandledErrors,
  recordHandledError,
} from "../src/lib/handled-error.ts";

describe("handled-error", () => {
  beforeEach(() => {
    clearHandledErrorsForTest();
  });

  test("extracts errno codes and checks expected codes", () => {
    const enoent = Object.assign(new Error("no such file"), { code: "ENOENT" });
    expect(errorCode(enoent)).toBe("ENOENT");
    expect(isErrno(enoent, "ENOENT")).toBe(true);
    expect(isErrno(enoent, "EACCES", "ENOENT")).toBe(true);
    expect(isErrno(enoent, "EACCES")).toBe(false);
    expect(errorCode(new Error("plain"))).toBeUndefined();
    expect(errorCode(null)).toBeUndefined();
    expect(errorCode("ENOENT")).toBeUndefined();
  });

  test("formats error messages from Error and non-Error throws", () => {
    expect(errorMessage(new Error("boom"))).toBe("boom");
    expect(errorMessage(new TypeError(""))).toBe("TypeError");
    expect(errorMessage("raw failure")).toBe("raw failure");
    expect(errorMessage(42)).toBe("42");
  });

  test("records handled errors into a bounded ring buffer and increments total count", () => {
    const err = Object.assign(new Error("gone"), { code: "ESRCH" });
    const rec = recordHandledError("process.probe", err);
    expect(rec.operation).toBe("process.probe");
    expect(rec.code).toBe("ESRCH");
    expect(rec.message).toBe("gone");
    expect(handledErrorCount()).toBe(1);
    expect(recentHandledErrors()).toEqual([rec]);

    for (let i = 0; i < 300; i += 1) {
      recordHandledError(`op.${i}`, new Error(`err-${i}`));
    }
    expect(handledErrorCount()).toBe(301);
    const recent = recentHandledErrors();
    expect(recent.length).toBe(256);
    expect(recent[recent.length - 1]?.operation).toBe("op.299");
  });

  test("logHandledError logs to console.error and records", () => {
    const logged: string[] = [];
    const orig = console.error;
    console.error = (...args: unknown[]) => {
      logged.push(args.map(String).join(" "));
    };
    try {
      const err = Object.assign(new Error("denied"), { code: "EACCES" });
      logHandledError("config.read", err);
    } finally {
      console.error = orig;
    }
    expect(handledErrorCount()).toBe(1);
    expect(logged).toEqual(["[handled-error] config.read: EACCES: denied"]);
  });
});
