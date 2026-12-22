import type { CurrentInventory } from "./current-inventory";

/** A function that a reviewed exclusion says its unit is reached through, at its reviewed source. */
export type ReachedThrough = { id: string; sha256: string };

/**
 * Answers whether the inventory reaches a unit only by way of the named functions. A record that excludes
 * everything behind Codex's approval review, for example, names that function here. Two features that share
 * a type each have a name in the list. If any other CodeMode code reaches the unit too, the record's reason
 * does not cover it and the unit counts as unreviewed.
 * This limits what a reviewed reason may claim; it never excludes a unit by itself.
 */
export class ScopeReach {
  private readonly references = new Map<string, string[]>();
  private readonly starts = new Set<string>();
  private readonly required = new Set<string>();
  private readonly hashes: Map<string, string>;
  private readonly behind = new Map<string, Set<string>>();

  constructor(inventory: CurrentInventory) {
    this.hashes = new Map(inventory.units.map(unit => [unit.id, unit.sha256]));
    for (const unit of inventory.units) if (unit.foreignScope?.state === "required") this.required.add(unit.id);
    for (const unit of inventory.units) {
      if (!this.required.has(unit.id)) continue;
      for (const { from } of unit.foreignScope!.incoming) {
        // A reference from anything outside the closure starts a route of its own.
        if (!this.required.has(from)) this.starts.add(from);
        const targets = this.references.get(from) ?? [];
        targets.push(unit.id);
        this.references.set(from, targets);
      }
    }
  }

  onlyThrough(id: string, entries: ReachedThrough[]): boolean {
    if (!entries.length || !this.required.has(id)) return false;
    if (entries.some(entry => this.hashes.get(entry.id) !== entry.sha256 || !this.required.has(entry.id))) return false;
    const named = new Set(entries.map(entry => entry.id)), key = [...named].sort().join("\n");
    let behind = this.behind.get(key);
    if (!behind) {
      const otherwise = this.reached(named);
      behind = new Set([...this.reached()].filter(unit => named.has(unit) || !otherwise.has(unit)));
      this.behind.set(key, behind);
    }
    return behind.has(id);
  }

  private reached(without = new Set<string>()): Set<string> {
    const seen = new Set(this.starts), queue = [...this.starts];
    for (let from = queue.pop(); from !== undefined; from = queue.pop()) {
      if (without.has(from)) continue;
      for (const target of this.references.get(from) ?? []) if (!seen.has(target)) { seen.add(target); queue.push(target); }
    }
    return seen;
  }
}
