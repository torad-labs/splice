# Deleted tests: integrations-topology (37)

### integrations/topology/src/test/kotlin/splice/topology/CaFileFindingTest.kt

| Test | Why it went | What still covers it |
|---|---|---|
| a ca_file holding plain text is a finding | **duplicate**: Plain-text and non-base64 PEM ca_file both hit the same CustomProviderChecks ca_file finding path, and the PEM test fails the same mistake. | CaFileFindingTest.kt > a ca_file holding a PEM block whose body is not base64 is a finding |

### integrations/topology/src/test/kotlin/splice/topology/ClientScriptsConfigTest.kt

| Test | Why it went | What still covers it |
|---|---|---|
| the switch reads as written, and an absent one states nothing | **duplicate**: The same switch, written false and absent, is checked by its effect. | DesktopLaunchFilesTest > every door session loads the script mod unless splice toml switches client scripts off |

### integrations/topology/src/test/kotlin/splice/topology/CodeModeConfigTest.kt

| Test | Why it went | What still covers it |
|---|---|---|
| TOML accepts every code mode state for custom ChatGPT provider and head names | **duplicate**: Its enabled=true parse of the provider is re-asserted by the code_mode_models test, which reads codeModeModels from the same team-chatgpt provider. | CodeModeConfigTest.kt > TOML code_mode_models replaces the default runner model list and a blank one takes the provider off |

### integrations/topology/src/test/kotlin/splice/topology/ConfigPartsTest.kt

| Test | Why it went | What still covers it |
|---|---|---|
| commenting a setting out covers all of its lines, and taking the prefix off gives the file back | **duplicate**: The comment-out and prefix-removal round trip is asserted by UpgradeChoicesTest through the real upgrade set-aside, the only production caller of commented(). | UpgradeChoicesTest.kt (set-aside lines and prefix-removal round trip, lines 26-27) |

### integrations/topology/src/test/kotlin/splice/topology/DecoderFailureTest.kt

| Test | Why it went | What still covers it |
|---|---|---|
| an unquoted value fails with its line first, and the quoted one decodes | **duplicate**: The 'Line N:' prefix that ConfigSchema reads is asserted end to end by StartConfigTest's boot refusal naming line 8; the quoted-decodes half is routine. | StartConfigTest.kt (line 221: 'splice.toml (line 8): the parser cannot read this line') |
| a missing required key fails, by name, when its provider is decoded alone | **duplicate**: A changed decoder wording or per-provider decode breaks that user-visible reason. | StartConfigTest > a missing required key takes off the one provider that lacks it, by name |

### integrations/topology/src/test/kotlin/splice/topology/DesktopWindowConfigTest.kt

| Test | Why it went | What still covers it |
|---|---|---|
| no desktop table reads with unset optional windows instead of hardcoded defaults | **duplicate**: It and the one-key parse assert explicit null for each window, catching any hardcoded default. | DesktopWindowConfigTest > a big window below the explicit standard window refuses boot |

### integrations/topology/src/test/kotlin/splice/topology/LanShareConfigTest.kt

| Test | Why it went | What still covers it |
|---|---|---|
| a remote command boots holding its address and nothing else | **duplicate**: It only reads back a remote command's URL, which the remote claude test asserts identically; the promised 'nothing else' is never checked. | LanShareConfigTest > a remote claude boots holding its address |

### integrations/topology/src/test/kotlin/splice/topology/LaunchProfilesConfigTest.kt

| Test | Why it went | What still covers it |
|---|---|---|
| of two profiles on one folder the second is refused, and the first keeps it | **duplicate**: Its two-profiles-one-folder refusal is the same duplicate-dir check the link test already fails on, and it is measured as redundant. | LaunchProfilesConfigTest > of two profiles that reach one folder through a link the second is refused |

### integrations/topology/src/test/kotlin/splice/topology/ResponsesProfileFindingsTest.kt

| Test | Why it went | What still covers it |
|---|---|---|
| non-pool gateway provider with non-positive context_window reports only context_window | **duplicate**: Its non-positive context_window refusal at the provider key is already asserted by the upgrade test's providers.realinfer.context_window case. | UpgradeFrom064TopologyTest > a provider value the gateway cannot serve still refuses boot |

### integrations/topology/src/test/kotlin/splice/topology/ServerConfigFindingsTest.kt

| Test | Why it went | What still covers it |
|---|---|---|
| a file with no server table is not asked for one | **duplicate**: Its only claim, that a file with no server table boots, is asserted by the hourly-prices file, which has no server table and must read Ready. | HourlyPricesFindingsTest > each provider that sets hourly_usd is priced by the hour, a whole number of dollars too |

### integrations/topology/src/test/kotlin/splice/topology/StartConfigTest.kt

| Test | Why it went | What still covers it |
|---|---|---|
| a head defined twice is off and its provider serves, while one definition starts | **duplicate**: Same reopened head: only that head goes off, providers stay, and the reason says defined twice. | ExampleConfigTest > a reopened head table takes that head off instead of unioning rosters - DR-44 |

### integrations/topology/src/test/kotlin/splice/topology/TomlStructurePreflightTest.kt

| Test | Why it went | What still covers it |
|---|---|---|
| reopening the FIRST table of a header-first config is a finding | **duplicate**: Reopens the first table of a header-first file, the same DR-96 mistake the 12531 test catches with the same 'defined twice' message and table name. | TomlStructurePreflightTest > a reopened table is named with the line where it was reopened |
| a preamble config still rejects a reopened non-first table | **duplicate**: Reopen detection is the same code; a preamble needs no separate path. | TomlStructurePreflightTest > a reopened table is named with the line where it was reopened |

### integrations/topology/src/test/kotlin/splice/topology/TopologyConfigOverridesTest.kt

| Test | Why it went | What still covers it |
|---|---|---|
| environment wins over topology for restart-applied settings | **duplicate**: Asserts environment beats the topology override layer. | ConfigServiceTest > layer precedence - overrides then file then env then runtime |
| tool_surface quirks table - absent parses null, present carries every field | **types-prove-it**: Constructs a ToolSurfaceConfig and reads each field back; the only real check is the nullable absent-to-null default, which the constructor's declared types already state. |  |
| non-client auth may configure its own upstream credential headers | **duplicate**: An api-key provider with its own Authorization header would be refused at construction there too. | ModelsProbeTest > configured auth still overrides resolved auth for standalone discovery |
| passthrough quirks are absent by default so a base profile survives | **restates-source**: Asserts six nullable QuirksConfig fields default to null, the literal '= null' in QuirksConfig.kt lines 138-151; it fails only when that literal is edited. |  |
| sol6 compaction trigger stays above eighty percent of its real window | **duplicate**: Re-asserts the sol6 reserve of 12892 that the thresholds test already pins through the same window arithmetic; any reserve change fails that test first. | TopologyConfigOverridesTest > codex rows compact at audited headroom for every client selector window |

### integrations/topology/src/test/kotlin/splice/topology/TopologyDiscoveryParseTest.kt

| Test | Why it went | What still covers it |
|---|---|---|
| a family written at the provider's top level, where it used to live, is left out and named | **duplicate**: A family at the provider's top level is just an undeclared key, and the generic unknown-key test asserts the same left-out-and-named result. | TopologyUnknownKeyTest > a key the schema does not declare is left out and named, never ignored in silence |
| one list alone parses, and a provider that names none admits every published model | **duplicate**: Parses a single exclude list and compares it with an empty default data class; the include/exclude parse test already covers the same parse path. | TopologyDiscoveryParseTest > include and exclude reach the provider as written |

### integrations/topology/src/test/kotlin/splice/topology/TopologyLoaderAbsenceTest.kt

| Test | Why it went | What still covers it |
|---|---|---|
| a dangling splice-toml symlink aborts loud, never materialized through | **duplicate**: Writing through the link needs a non-exclusive claim, caught there. Removing the NOFOLLOW check alone leaves this test green. | TopologyLoaderAbsenceTest > a concurrent creator between proven absence and the claim wins |
| genuine absence still materializes the starter | **duplicate**: Asserts the starter is created, with its contents, mode and digest. | FirstRunTopologyTest > a first-run topology has no plan or head and is owner-only |
| an empty SPLICE_CONFIG or XDG_CONFIG_HOME is unset, as the launch shim reads it | **duplicate**: Empty SPLICE_CONFIG and XDG_CONFIG_HOME meaning unset is asserted by the selector test, which sets both to empty and checks the default file paths. | TopologyStatePathsTest > switching config selectors keeps each topology with its own credentials |

### integrations/topology/src/test/kotlin/splice/topology/TopologyStatePathsTest.kt

| Test | Why it went | What still covers it |
|---|---|---|
| a declared state_dir wins over the environment, as the daemon resolves it | **duplicate**: Declared state_dir beating SPLICE_STATE_DIR is asserted again by the current() test, which sets both and expects the declared folder. | TopologyStatePathsTest > current reads splice toml and never materializes a starter |

### integrations/topology/src/test/kotlin/splice/topology/TopologyWriterOwnerOnlyTest.kt

| Test | Why it went | What still covers it |
|---|---|---|
| a config directory linked into a dotfiles repo gets no backup in that repo - V4-284 (3) | **duplicate**: Its dotfiles-directory listing assertion repeats the one in the file-link test, which would fail for the same backup-written-into-the-repo mistake. | TopologyWriterOwnerOnlyTest > a console edit through a linked splice toml keeps the link and edits its target - V4-279 |

### integrations/topology/src/test/kotlin/splice/topology/TopologyWriterRoundTripTest.kt

| Test | Why it went | What still covers it |
|---|---|---|
| a changed value is rewritten in place and its comment survives | **duplicate**: A changed string rewritten in place with its comment is the same mechanism the changed-number test checks byte for byte, with the comment kept. | TopologyWriterRoundTripTest > a changed number keeps the spacing and comment after it |
| an added key lands after the last key of its own table | **duplicate**: An added key landing after the last key of its table is asserted byte-for-byte by the default-values test inside [providers.ex.quirks]. | TopologyWriterRoundTripTest > a table the file spells with only default values is written into, not appended twice |
| a removed key leaves with its line and nothing else moves | **duplicate**: Removing one line and leaving the rest unchanged is asserted by the unknown-line test, which checks the file equals BASE after removal. | TopologyWriterRoundTripTest > an unknown line is removed with a backup, and a line splice reads is not |
| a new sub-table of an existing table is appended as a section | **duplicate**: Same JsonObject append branch, byte-exact. | TopologyWriterRoundTripTest > an added table is appended as its own section |
| a refused write leaves the file byte-identical and takes no backup | **duplicate**: A refused write leaving the file byte-identical is asserted by the refusal test right after it, which also checks the file is unchanged. | TopologyWriterRoundTripTest > an edit that brings a finding of its own is refused, whatever is already off |

### integrations/topology/src/test/kotlin/splice/topology/TopologyWriterTest.kt

| Test | Why it went | What still covers it |
|---|---|---|
| a changed value lands, with the old bytes in a dated backup | **duplicate**: Same dated backup name; its lands() helper asserts new bytes and old bytes in backup. | TopologyWriterRoundTripTest > the backup is named for the second and the old bytes, and a second write keeps both |
| an edit that would not parse is refused before any byte moves | **duplicate**: Its parse-refusal path is asserted with the same message and untouched-file checks inside the roster-served test, and the model_slots test hits it too. | TopologyWriterTest > a head roster naming a model its endpoint served is not refused as undeclared |

### integrations/topology/src/test/kotlin/splice/topology/UpgradeFrom032TopologyTest.kt

| Test | Why it went | What still covers it |
|---|---|---|
| every head in the 0-3-2 example carries the non-empty names 0-4-0 now requires | **cannot-fail**: It only re-checks that the vendored 0.3.2 fixture has non-blank discovery prefixes; no product code change can turn it red, and the real refusal lives in HeadCatalogStatics. |  |

### integrations/topology/src/test/kotlin/splice/topology/v4376/KnobOverrideChecksTest.kt

| Test | Why it went | What still covers it |
|---|---|---|
| a bool word boot does not read is refused | **duplicate**: A different bool word goes through the same assertRefusedLikeBoot path and the same boot reason check as the empty-trace test. | KnobOverrideChecksTest > an empty trace is refused with boot's own reason |
| a number that does not parse is refused | **duplicate**: A non-parsing number is refused by the same coercion check that the defaults test exercises with the same value, so this adds no failing case. | KnobOverrideChecksTest > a bad value in the free-form defaults table is refused at defaults |
| false and a number boot reads still land | **duplicate**: That kept test shows a valid override is not refused; writer landing is covered by TopologyWriter tests. | KnobOverrideChecksTest > the refusal names the head that carries the bad value, and only that one |
