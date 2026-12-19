// Golden parity for tools/e2e/src/compat/python-json.ts against CPython's json module.
//
// The fixtures were captured from CPython 3.14 and checked against the existing compat layer before
// any compat code was changed. Ordinary JSON.parse/JSON.stringify is not a substitute: it reorders
// integer-like keys, rounds integers past 2^53 and drops the int/float/exponent spelling. These
// tests pin the exact bytes the harness receipts and wire payloads depend on.
import { describe, expect, test } from "bun:test";
import { readFileSync } from "node:fs";
import { join } from "node:path";
import {
  dumps, dumpsIndent, floatRepr, fromJS, isPyNum, isPyObj, JSONDecodeError, loads, loadsBytes, num, obj, objGet,
} from "../src/compat/python-json.ts";

interface Golden {
  dumps: { name: string; input: string; expected: string }[];
  separators: { input: string; itemSep: string; keySep: string; expected: string }[];
  indent: { input: string; expected: string };
  errors: { input: string; message: string; pos: number }[];
  loadsBytes: { name: string; hex: string; expected?: string; errorName?: string }[];
}

const golden = JSON.parse(
  readFileSync(join(import.meta.dir, "fixtures/python-compat/json-golden.json"), "utf8"),
) as Golden;

function thrown(fn: () => unknown): Error {
  try {
    fn();
  } catch (error) {
    return error as Error;
  }
  throw new Error("expected a throw");
}

describe("python-json golden parity", () => {
  for (const c of golden.dumps) {
    test(`dumps/loads: ${c.name}`, () => {
      expect(dumps(loads(c.input))).toBe(c.expected);
    });
  }

  test("dumps separators=(item, key)", () => {
    for (const c of golden.separators) {
      expect(dumps(loads(c.input), c.itemSep, c.keySep)).toBe(c.expected);
    }
  });

  test("dumpsIndent layout", () => {
    expect(dumpsIndent(loads(golden.indent.input), 2)).toBe(golden.indent.expected);
  });

  test("native JSON.parse/stringify differs on the same inputs", () => {
    const order = '{"b":1,"10":2,"2":3,"a":4}';
    expect(JSON.stringify(JSON.parse(order))).toBe('{"2":3,"10":2,"b":1,"a":4}');
    expect(JSON.stringify(JSON.parse("1.0"))).toBe("1");
    expect(String(JSON.parse("123456789012345678901234567890"))).toBe("1.2345678901234568e+29");
  });

  for (const c of golden.errors) {
    test(`JSONDecodeError: ${JSON.stringify(c.input)}`, () => {
      const error = thrown(() => loads(c.input));
      expect(error).toBeInstanceOf(JSONDecodeError);
      expect(error).toBeInstanceOf(SyntaxError);
      expect(error.name).toBe("JSONDecodeError");
      expect(error.message).toBe(c.message);
      expect((error as JSONDecodeError).pos).toBe(c.pos);
    });
  }

  for (const c of golden.loadsBytes) {
    test(`loadsBytes: ${c.name}`, () => {
      const bytes = Uint8Array.from(Buffer.from(c.hex, "hex"));
      if (c.errorName !== undefined) {
        const error = thrown(() => loadsBytes(bytes));
        expect(error.name).toBe(c.errorName);
        expect(error).toBeInstanceOf(SyntaxError);
        return;
      }
      expect(dumps(loadsBytes(bytes))).toBe(c.expected as string);
    });
  }

  test("tagged constructors keep order, int/float kind and missing lookups", () => {
    const o = obj([["b", num("1")], ["a", num("1.0")]]);
    expect(objGet(o, "a")).toEqual({ __pyNum: "1.0", isFloat: true });
    expect(objGet(o, "missing")).toBeNull();
    expect(isPyNum(num("12"))).toBe(true);
    expect(isPyNum(num("12.0"))).toBe(true);
    expect(isPyObj(o)).toBe(true);
    expect(isPyNum(loads("1")) && (loads("1") as { isFloat: boolean }).isFloat).toBe(false);
    expect(fromJS({ x: [1, 1.5, null, true, "s"] })).toEqual(
      obj([["x", [num("1"), num("1.5"), null, true, "s"]]]),
    );
  });

  test("floatRepr follows repr(float)", () => {
    expect(floatRepr("1e-5")).toBe("1e-05");
    expect(floatRepr("1e16")).toBe("1e+16");
    expect(floatRepr("-0.0")).toBe("-0.0");
    expect(floatRepr("1000000000000000.0")).toBe("1000000000000000.0");
    expect(floatRepr("NaN")).toBe("NaN");
    expect(floatRepr("-Infinity")).toBe("-Infinity");
  });
});
