// Mathematical verification of the deterministic 2-way (pairwise) covering-array generator
// and Splice's 5-axis convention matrix. Hermetic, <50 ms, needs no built jar.

import { describe, expect, test } from "bun:test";
import {
  enumerateValidRows,
  generatePairwiseMatrix,
  generateSpliceConventionMatrix,
  isValidSpliceConventionRow,
  SPLICE_CONVENTION_AXES,
  verifyPairwiseCoverage,
} from "../src/matrix/pict-generator.ts";

describe("2-way pairwise covering-array generator", () => {
  test("covers 100% of legal 2-way pairs across Splice's 5 convention axes deterministically", () => {
    const first = generateSpliceConventionMatrix();
    const second = generateSpliceConventionMatrix();

    // Deterministic byte-for-byte order across runs and machines.
    expect(second).toEqual(first);

    const stats = verifyPairwiseCoverage(
      SPLICE_CONVENTION_AXES,
      first,
      isValidSpliceConventionRow,
    );

    // Exhaustive valid space is >800 rows; 2-way covering array compresses it >30x into ~20-26 rows
    // while covering every single reachable 2-way parameter interaction.
    expect(stats.totalCartesian).toBeGreaterThan(800);
    expect(stats.coveredPairCount).toBe(stats.reachablePairCount);
    expect(first.length).toBeGreaterThanOrEqual(20);
    expect(first.length).toBeLessThanOrEqual(28);

    // Every value of every axis appears in the generated matrix.
    for (const axis of SPLICE_CONVENTION_AXES) {
      for (const value of axis.values) {
        const present = first.some((row) => row[axis.name] === value);
        expect(present, `missing ${axis.name}=${value}`).toBe(true);
      }
    }
  });

  test("verifyPairwiseCoverage fails closed when a row is dropped or violates a constraint", () => {
    const axes = [
      { name: "a", values: ["a1", "a2", "a3"] },
      { name: "b", values: ["b1", "b2", "b3"] },
      { name: "c", values: ["c1", "c2", "c3"] },
    ] as const;
    const isValid = (row: { readonly a: string; readonly b: string; readonly c: string }) =>
      !(row.a === "a3" && row.b === "b3");

    const allValid = enumerateValidRows(axes, isValid);
    expect(allValid.some((r) => r.a === "a3" && r.b === "b3")).toBe(false);

    const matrix = generatePairwiseMatrix(axes, isValid);
    const verified = verifyPairwiseCoverage(axes, matrix, isValid);
    expect(verified.coveredPairCount).toBe(verified.reachablePairCount);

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
  });
});
