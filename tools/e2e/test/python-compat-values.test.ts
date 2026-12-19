// Golden parity for tools/e2e/src/compat/python-values.ts: Python equality/hashing over the tagged
// number tree (big integers stay exact, 1 == 1.0 == True, NaN != NaN), accessors and the exception
// hierarchy whose names the harness receipts record.
import { describe, expect, test } from "bun:test";
import { readFileSync } from "node:fs";
import { join } from "node:path";
import { obj, objGet, type PyValue } from "../src/compat/python-json.ts";
import {
  argparse, at, AttributeError, ConnectionRefusedError, cpCompare, FileNotFoundError, gaierror, get, hashKey,
  isHTTPException, isKeyError, isOSError, isTypeError, isValueError, iter, KeyError, numValue,
  OSError, osError, pyEq, pyIn, pyInt, pyName, pyRepr, pyReprList, pyRoundInt, pyRstrip, pySplitlines, pyFloat,
  RemoteDisconnected, setKey, SSLCertVerificationError, sub, TimeoutError, TimeoutExpired, truthy, typeName,
  ValueError,
} from "../src/compat/python-values.ts";

interface ValuesGolden {
  pyInt: { input: string; expected: number }[];
  pyIntErrors: { input: string; message: string }[];
  pyFloat: { input: string; expected?: number; special?: string }[];
  pyFloatErrors: { input: string; message: string }[];
  pyRoundInt: { input: number; expected: number }[];
  pyRepr: { input: string; expected: string }[];
  pySplitlines: { input: string; expected: string[] }[];
}

const golden = JSON.parse(
  readFileSync(join(import.meta.dir, "fixtures/python-compat/values-golden.json"), "utf8"),
) as ValuesGolden;

const num = (token: string): PyValue => ({
  __pyNum: token, isFloat: /[.eE]/.test(token) || token === "NaN" || token.includes("Infinity"),
});

function thrown(fn: () => unknown): Error {
  try {
    fn();
  } catch (error) {
    return error as Error;
  }
  throw new Error("expected a throw");
}

describe("python-values golden parity", () => {
  test("pyInt accepted literals", () => {
    for (const c of golden.pyInt) expect(pyInt(c.input)).toBe(c.expected);
  });

  test("pyInt error messages", () => {
    for (const c of golden.pyIntErrors) {
      const error = thrown(() => pyInt(c.input));
      expect(error).toBeInstanceOf(ValueError);
      expect(error.name).toBe("ValueError");
      expect(error.message).toBe(c.message);
    }
  });

  test("pyFloat accepted literals and specials", () => {
    for (const c of golden.pyFloat) {
      if (c.special !== undefined) {
        const value = pyFloat(c.input);
        if (c.special === "NaN") expect(Number.isNaN(value)).toBe(true);
        else if (c.special === "Infinity") expect(value).toBe(Infinity);
        else expect(value).toBe(-Infinity);
      } else {
        expect(pyFloat(c.input)).toBe(c.expected as number);
      }
    }
  });

  test("pyFloat error messages", () => {
    for (const c of golden.pyFloatErrors) {
      const error = thrown(() => pyFloat(c.input));
      expect(error).toBeInstanceOf(ValueError);
      expect(error.message).toBe(c.message);
    }
  });

  test("pyRoundInt ties to even", () => {
    for (const c of golden.pyRoundInt) expect(pyRoundInt(c.input)).toBe(c.expected);
  });

  test("pyRepr golden", () => {
    for (const c of golden.pyRepr) expect(pyRepr(c.input)).toBe(c.expected);
    expect(pyReprList(["a", "b'c"])).toBe("['a', \"b'c\"]");
  });

  test("pySplitlines golden", () => {
    for (const c of golden.pySplitlines) expect(pySplitlines(c.input)).toEqual(c.expected);
  });

  test("pyEq keeps integers past 2^53 exact and follows numeric equality", () => {
    expect(pyEq(num("9007199254740993"), num("9007199254740992"))).toBe(false);
    expect(pyEq(num("9007199254740993"), num("9007199254740992.0"))).toBe(false);
    expect(pyEq(num("9007199254740993"), num("9007199254740993"))).toBe(true);
    expect(pyEq(num("123456789012345678901234567890"), num("123456789012345678901234567891"))).toBe(false);
    expect(pyEq(num("1"), num("1.0"))).toBe(true);
    expect(pyEq(true, num("1"))).toBe(true);
    expect(pyEq(false, num("0.0"))).toBe(true);
    expect(pyEq(num("NaN"), num("NaN"))).toBe(false);
    expect(pyEq(num("-0.0"), num("0"))).toBe(true);
  });

  test("pyEq compares dicts by key set and arrays by element", () => {
    const a = obj([["a", num("1")], ["b", [num("2"), "x"]]]);
    const b = obj([["b", [num("2.0"), "x"]], ["a", num("1.0")]]);
    expect(pyEq(a, b)).toBe(true);
    expect(pyEq(a, obj([["a", num("1")]]))).toBe(false);
    expect(pyEq([num("1")], [num("1.0")])).toBe(true);
    expect(pyEq([num("1")], [num("1"), num("1")])).toBe(false);
    expect(pyIn(num("1.0"), [num("1"), num("2")])).toBe(true);
  });

  test("hashKey matches Python's hash/== key equivalence", () => {
    expect(hashKey(num("1"))).toBe(hashKey(num("1.0")));
    expect(hashKey(num("1"))).toBe(hashKey(true));
    expect(hashKey(num("9007199254740993"))).not.toBe(hashKey(num("9007199254740992")));
    expect(hashKey(num("NaN"))).not.toBe(hashKey(num("NaN")));
    expect(hashKey(null)).toBe("None");
    expect(hashKey("s")).toBe("s:s");
    expect(thrown(() => hashKey([num("1")]))).toBeInstanceOf(TypeError);
    expect(thrown(() => hashKey(obj([]))).name).toBe("TypeError");
  });

  test("accessors raise the Python exception classes", () => {
    expect(get(obj([["a", num("1")]]), "a")).toEqual(num("1"));
    expect(get(obj([]), "a")).toBeNull();
    expect(get(obj([]), "a", "d")).toBe("d");
    expect(thrown(() => get([], "a"))).toBeInstanceOf(AttributeError);
    expect(thrown(() => get([], "a")).message).toBe("'list' object has no attribute 'get'");
    expect(sub(obj([["a", "x"]]), "a")).toBe("x");
    expect(thrown(() => sub(obj([]), "missing"))).toBeInstanceOf(KeyError);
    expect(thrown(() => sub(obj([]), "missing")).message).toBe("'missing'");
    expect(thrown(() => sub([], "a"))).toBeInstanceOf(TypeError);
    expect(thrown(() => sub("s", "a"))).toBeInstanceOf(TypeError);
    expect(at([num("1"), num("2")], -1)).toEqual(num("2"));
    expect(at("é😀", -1)).toBe("😀");
    expect(thrown(() => at([num("1")], 1))).toBeInstanceOf(Error);
    expect(thrown(() => at([num("1")], 1)).name).toBe("IndexError");
    expect(iter(obj([["a", "1"], ["b", "2"]]))).toEqual(["a", "b"]);
    expect(iter("é😀")).toEqual(["é", "😀"]);
    expect(thrown(() => iter(num("1")))).toBeInstanceOf(TypeError);
  });

  test("setKey updates in place or appends, preserving order", () => {
    const o = obj([["a", "1"], ["b", "2"]]);
    setKey(o, "a", "9");
    setKey(o, "c", "3");
    expect(o.__pyObj).toEqual([["a", "9"], ["b", "2"], ["c", "3"]]);
  });

  test("truthiness, typeName and numValue", () => {
    expect(truthy(null)).toBe(false);
    expect(truthy(false)).toBe(false);
    expect(truthy(num("0"))).toBe(false);
    expect(truthy(num("0.0"))).toBe(false);
    expect(truthy("")).toBe(false);
    expect(truthy([])).toBe(false);
    expect(truthy(obj([]))).toBe(false);
    expect(truthy(true)).toBe(true);
    expect(truthy(num("0.1"))).toBe(true);
    expect(truthy(obj([["a", null]]))).toBe(true);
    expect(typeName(null)).toBe("NoneType");
    expect(typeName(true)).toBe("bool");
    expect(typeName("s")).toBe("str");
    expect(typeName([])).toBe("list");
    expect(typeName(num("1"))).toBe("int");
    expect(typeName(num("1.0"))).toBe("float");
    expect(typeName(obj([]))).toBe("dict");
    expect(numValue(true)).toBe(1);
    expect(numValue(num("9007199254740993"))).toBe(9007199254740992);
    expect(objGet(obj([["k", "v"]]), "k")).toBe("v");
  });

  test("pyRstrip uses Python's whitespace set", () => {
    expect(pyRstrip("a \t\n\r\x0b\x0c\x1c\x1d\x1e\x1f\x85\xa0\u2003\u3000")).toBe("a");
    expect(pyRstrip("\ufeffa")).toBe("\ufeffa");
  });

  test("cpCompare sorts by code point, not UTF-16 unit", () => {
    expect(cpCompare("\u{1F600}", "\uE000")).toBeGreaterThan(0);
    expect(["\u{1F600}", "\uE000"].sort()).toEqual(["\u{1F600}", "\uE000"]);
    expect(["\u{1F600}", "\uE000"].sort(cpCompare)).toEqual(["\uE000", "\u{1F600}"]);
    expect(cpCompare("a", "ab")).toBeLessThan(0);
    expect(cpCompare("a", "a")).toBe(0);
  });

  test("exception names and hierarchy", () => {
    expect(new ValueError("x").name).toBe("ValueError");
    expect(pyName(new KeyError("x"))).toBe("KeyError");
    expect(isValueError(new SyntaxError("json"))).toBe(true);
    expect(isKeyError(new KeyError("x"))).toBe(true);
    expect(isTypeError(new TypeError("x"))).toBe(true);
    expect(isOSError(new OSError("x"))).toBe(true);
    expect(isOSError(new FileNotFoundError("x"))).toBe(true);
    expect(isHTTPException(new RemoteDisconnected("closed"))).toBe(true);
    expect(new RemoteDisconnected("x")).toBeInstanceOf(Error);
    const timeout = new TimeoutExpired(["cmd", "arg"], 3);
    expect(timeout.message).toBe("Command '['cmd', 'arg']' timed out after 3 seconds");
    expect(timeout.name).toBe("TimeoutExpired");
  });

  test("osError maps Node error codes to Python OSError subclasses", () => {
    const enoent = osError({ code: "ENOENT", message: "nope" }, "/x") as FileNotFoundError;
    expect(enoent).toBeInstanceOf(FileNotFoundError);
    expect(enoent.name).toBe("FileNotFoundError");
    expect(enoent.errno).toBe(2);
    expect(enoent.message).toBe("[Errno 2] No such file or directory: '/x'");
    const refused = osError({ code: "ECONNREFUSED" });
    expect(refused).toBeInstanceOf(ConnectionRefusedError);
    expect(refused.message).toBe("[Errno 111] Connection refused");
    const timedOut = osError({ code: "ETIMEDOUT" });
    expect(timedOut).toBeInstanceOf(TimeoutError);
    const dns = osError({ code: "ENOTFOUND" });
    expect(dns).toBeInstanceOf(gaierror);
    expect(dns.message).toBe("[Errno -2] Name or service not known");
    const tls = osError({ code: "ERR_TLS_CERT_ALTNAME_INVALID", message: "cert mismatch" });
    expect(tls).toBeInstanceOf(SSLCertVerificationError);
    const unknown = osError({ code: "EWHATEVER", message: "raw" });
    expect(unknown).toBeInstanceOf(OSError);
    expect(unknown.message).toBe("raw");
  });

  test("argparse accepts flags, abbreviations, negative numbers and typed values", () => {
    const spec = [
      { flag: "--alpha", kind: "int" as const },
      { flag: "--beta", kind: "float" as const, dflt: 2.5 },
      { flag: "--flag", kind: "true" as const },
      { flag: "--name", kind: "str" as const, dflt: "default" },
    ];
    expect(argparse(["--alpha", "-5", "--flag", "--name", "x"], spec, "prog", "usage\n", "help\n")).toEqual({
      alpha: -5, beta: 2.5, flag: true, name: "x",
    });
    expect(argparse(["--al", "3", "--be", "1.5"], spec, "prog", "usage\n", "help\n")).toEqual({
      alpha: 3, beta: 1.5, flag: false, name: "default",
    });
    expect(argparse(["--alpha=-7", "--flag"], spec, "prog", "usage\n", "help\n")).toEqual({
      alpha: -7, beta: 2.5, flag: true, name: "default",
    });
  });
});
