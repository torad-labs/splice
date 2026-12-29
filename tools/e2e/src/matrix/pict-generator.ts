// Deterministic, zero-dependency 2-way (pairwise) covering-array generator with forbidden-pair
// constraints and mathematical coverage verification for Splice's E2E convention matrix.

export interface MatrixAxis<K extends string = string, V extends string = string> {
  readonly name: K;
  readonly values: readonly V[];
}

export type RowShape<Axes extends readonly MatrixAxis[]> = {
  readonly [A in Axes[number] as A["name"]]: A["values"][number];
};

export type RowPredicate<Row extends Record<string, string>> = (row: Row) => boolean;

/** The whole tuple, so no value can spell another pair's key. */
function pairKey(axisA: string, valA: string, axisB: string, valB: string): string {
  return JSON.stringify([axisA, valA, axisB, valB]);
}

/** Enumerate every Cartesian row across `axes` that satisfies `isValid`. */
export function enumerateValidRows<const Axes extends readonly MatrixAxis[]>(
  axes: Axes,
  isValid: RowPredicate<RowShape<Axes>> = () => true,
): RowShape<Axes>[] {
  const results: RowShape<Axes>[] = [];
  const current: Record<string, string> = {};

  const walk = (index: number) => {
    if (index === axes.length) {
      const candidate = { ...current } as RowShape<Axes>;
      if (isValid(candidate)) results.push(candidate);
      return;
    }
    const axis = axes[index]!;
    for (const val of axis.values) {
      current[axis.name] = val;
      walk(index + 1);
    }
  };

  walk(0);
  return results;
}

/** All 2-way `(axisA=valA, axisB=valB)` keys reachable by at least one valid row. */
export function reachablePairs<const Axes extends readonly MatrixAxis[]>(
  axes: Axes,
  validRows: readonly RowShape<Axes>[],
): Set<string> {
  const pairs = new Set<string>();
  for (const row of validRows) {
    const record = row as Record<string, string>;
    for (let i = 0; i < axes.length; i++) {
      const a = axes[i]!;
      for (let j = i + 1; j < axes.length; j++) {
        const b = axes[j]!;
        pairs.add(pairKey(a.name, record[a.name]!, b.name, record[b.name]!));
      }
    }
  }
  return pairs;
}

/**
 * Deterministically builds a compact 2-way covering array using greedy maximum-uncovered-pair
 * selection with lexicographic tie-breaking (ipog/greedy hybrid; deterministic across platforms).
 */
export function generatePairwiseMatrix<const Axes extends readonly MatrixAxis[]>(
  axes: Axes,
  isValid: RowPredicate<RowShape<Axes>> = () => true,
): RowShape<Axes>[] {
  const validRows = enumerateValidRows(axes, isValid);
  const uncovered = reachablePairs(axes, validRows);
  const selected: RowShape<Axes>[] = [];
  const usedIndices = new Set<number>();

  // Track value usage frequencies to spread tie-breaks evenly across rare levels.
  const usageCounts = new Map<string, number>();

  while (uncovered.size > 0) {
    let bestIdx = -1;
    let bestGain = -1;
    let bestRarityScore = Number.POSITIVE_INFINITY;

    for (let r = 0; r < validRows.length; r++) {
      if (usedIndices.has(r)) continue;
      const row = validRows[r]! as Record<string, string>;
      let gain = 0;
      for (let i = 0; i < axes.length; i++) {
        const a = axes[i]!;
        for (let j = i + 1; j < axes.length; j++) {
          const b = axes[j]!;
          if (uncovered.has(pairKey(a.name, row[a.name]!, b.name, row[b.name]!))) {
            gain += 1;
          }
        }
      }
      if (gain === 0) continue;

      let rarity = 0;
      for (const axis of axes) {
        rarity += usageCounts.get(`${axis.name}=${row[axis.name]!}`) ?? 0;
      }

      if (gain > bestGain || (gain === bestGain && rarity < bestRarityScore)) {
        bestGain = gain;
        bestRarityScore = rarity;
        bestIdx = r;
      }
    }

    if (bestIdx < 0) {
      throw new Error(`pairwise generator stalled with ${uncovered.size} reachable pairs uncovered`);
    }

    usedIndices.add(bestIdx);
    const chosen = validRows[bestIdx]!;
    selected.push(chosen);
    const record = chosen as Record<string, string>;

    for (let i = 0; i < axes.length; i++) {
      const a = axes[i]!;
      const keyA = `${a.name}=${record[a.name]!}`;
      usageCounts.set(keyA, (usageCounts.get(keyA) ?? 0) + 1);
      for (let j = i + 1; j < axes.length; j++) {
        const b = axes[j]!;
        uncovered.delete(pairKey(a.name, record[a.name]!, b.name, record[b.name]!));
      }
    }
  }

  return selected;
}

/** Verifies that `selected` covers 100% of legal 2-way pairs and satisfies `isValid` on every row. */
export function verifyPairwiseCoverage<const Axes extends readonly MatrixAxis[]>(
  axes: Axes,
  selected: readonly RowShape<Axes>[],
  isValid: RowPredicate<RowShape<Axes>> = () => true,
): { readonly totalCartesian: number; readonly reachablePairCount: number; readonly coveredPairCount: number } {
  for (const [idx, row] of selected.entries()) {
    const unknown = axes.find((axis) => !axis.values.includes((row as Record<string, string>)[axis.name]!));
    if (unknown) throw new Error(`selected row ${idx} has no level of axis ${unknown.name}: ${JSON.stringify(row)}`);
    if (!isValid(row)) {
      throw new Error(`selected row ${idx} violates constraint predicate: ${JSON.stringify(row)}`);
    }
  }
  const validRows = enumerateValidRows(axes, isValid);
  const expected = reachablePairs(axes, validRows);
  const covered = reachablePairs(axes, selected);
  const missing = [...expected].filter((key) => !covered.has(key));
  if (missing.length > 0) {
    throw new Error(`pairwise matrix missed ${missing.length} legal 2-way pair(s): ${missing.slice(0, 5).join(", ")}`);
  }
  return {
    totalCartesian: validRows.length,
    reachablePairCount: expected.size,
    coveredPairCount: covered.size,
  };
}

// ── Splice 5-Axis Convention & Drift Matrix Definition ──────────────────────────────────────────

export const SPLICE_CONVENTION_AXES = [
  {
    name: "footprint",
    values: [
      "fresh",
      "legacy_claude_codex",
      "dual_root_empty_new",
      "v064_multi_head",
      "corrupt_desktop_and_stale_lock",
    ],
  },
  {
    name: "configLayout",
    values: [
      "pure_convention",
      "custom_xdg",
      "toml_tilde_state_dir",
      "custom_port_in_toml",
    ],
  },
  {
    name: "shellEnv",
    values: [
      "clean_shell",
      "minimal_path_linked_java",
      "leaked_same_state_dir",
      "leaked_foreign_port",
    ],
  },
  {
    name: "systemPolicy",
    values: [
      "clean_bundled_seatd",
      "external_seatd_on_path",
      "code_mdm_org_policy",
      "desktop_mdm_locked",
    ],
  },
  {
    name: "surface",
    values: [
      "piped_install_and_door_turn",
      "desktop_on_launch_and_off",
      "typescript_mod_and_ui_contract",
      "doctor_status_and_uninstall",
    ],
  },
] as const satisfies readonly MatrixAxis[];

export type SpliceConventionRow = RowShape<typeof SPLICE_CONVENTION_AXES>;

/**
 * Physical domain constraints between axes:
 * - `legacy_claude_codex` and `dual_root_empty_new` test automatic filesystem root adoption when
 *   `state_dir` is NOT explicitly overridden in `splice.toml` or leaked via `SPLICE_STATE_DIR`.
 * - `piped_install_and_door_turn` starts from a machine without a pre-linked `~/.local/share/splice/java`
 *   unless `footprint` already has an install (`v064_multi_head`), so `minimal_path_linked_java`
 *   applies to post-install surfaces or `v064_multi_head`.
 * - `desktop_mdm_locked` specifically blocks `desktop_on_launch_and_off`'s activation path, which
 *   is tested as an explicit MDM refusal assertion when those two meet; it remains valid!
 * - `leaked_foreign_port` tests CLI isolation/refusal against an unreachable/foreign port, so
 *   journeys that boot and drive the default door (`piped_install_and_door_turn`, `typescript_mod_and_ui_contract`)
 *   pair with reachable shells while `doctor_status_and_uninstall` and `desktop_on_launch_and_off` exercise it.
 */
export function isValidSpliceConventionRow(row: SpliceConventionRow): boolean {
  if (
    (row.footprint === "legacy_claude_codex" || row.footprint === "dual_root_empty_new") &&
    (row.configLayout === "toml_tilde_state_dir" || row.shellEnv === "leaked_same_state_dir")
  ) {
    return false;
  }
  if (
    row.shellEnv === "minimal_path_linked_java" &&
    row.surface === "piped_install_and_door_turn" &&
    row.footprint !== "v064_multi_head"
  ) {
    return false;
  }
  if (
    row.shellEnv === "leaked_foreign_port" &&
    (row.surface === "piped_install_and_door_turn" || row.surface === "typescript_mod_and_ui_contract")
  ) {
    return false;
  }
  return true;
}

export function generateSpliceConventionMatrix(): SpliceConventionRow[] {
  return generatePairwiseMatrix(SPLICE_CONVENTION_AXES, isValidSpliceConventionRow);
}
