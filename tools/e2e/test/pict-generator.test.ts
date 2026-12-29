// Mathematical verification of the deterministic 2-way (pairwise) covering-array generator
// and Splice's 5-axis convention matrix. Hermetic, <50 ms, needs no built jar.

import { describe, expect, test } from "bun:test";
import {
  enumerateValidRows,
  generatePairwiseMatrix,
  verifyPairwiseCoverage,
} from "../src/matrix/pict-generator.ts";

describe("2-way pairwise covering-array generator", () => {
  test("verifyPairwiseCoverage fails closed when a row is dropped or violates a constraint", () => {
    const axes = [
      { name: "a", values: ["a1", "a2", "a3"] },
      { name: "b", values: ["b1", "b2", "b3"] },
      { name: "c", values: ["c1", "c2", "c3"] },
    ] as const;
    const isValid = (row: { readonly a: string; readonly b: string; readonly c: string }) =>
      !(row.a === "a3" && row.b === "b3");

    // By hand: 27 rows less the 3 with a3 and b3; 8 pairs of a and b, 9 of a and c, 9 of b and c.
    const allValid = enumerateValidRows(axes, isValid);
    expect(allValid).toHaveLength(24);
    expect(allValid.some((r) => r.a === "a3" && r.b === "b3")).toBe(false);

    const matrix = generatePairwiseMatrix(axes, isValid);
    const verified = verifyPairwiseCoverage(axes, matrix, isValid);
    expect(verified.coveredPairCount).toBe(26);
    expect(verified.reachablePairCount).toBe(26);

    // Dropping the first row leaves uncovered pairs and must throw.
    expect(() => verifyPairwiseCoverage(axes, matrix.slice(1), isValid)).toThrow(/missed/);

    // Injecting a constraint-violating row must throw.
    expect(() =>
      verifyPairwiseCoverage(
        axes,
        [...matrix, { a: "a3", b: "b3", c: "c1" }],
        isValid,
      ),
    ).toThrow(/violates constraint/);

    // A level the axis does not have must throw, however complete the other rows are.
    expect(() => verifyPairwiseCoverage(axes, [...matrix, { a: "a4", b: "b1", c: "c1" } as never], isValid)).toThrow(/no level of axis a/);

    // Values that spell another pair's text stay their own pairs.
    const lookalikes = [{ name: "a", values: ["x", "x&&b=y"] }, { name: "b", values: ["y&&b=z", "z"] }] as const;
    expect(verifyPairwiseCoverage(lookalikes, generatePairwiseMatrix(lookalikes)).reachablePairCount).toBe(4);
  });
});
