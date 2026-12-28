# Deleted tests: tools-release (36)

### tools/release/test/accept.test.ts

| Test | Why it went | What still covers it |
|---|---|---|
| a shim with no sh marker fails the version comparison rather than passing it | **duplicate**: A markerless launcher is still refused by the later shimMarkers check; only the refusal wording differs. The version mismatch refusal is asserted elsewhere. | release accept > the launcher and the jar must agree on a version |

### tools/release/test/changelog.test.ts

| Test | Why it went | What still covers it |
|---|---|---|
| a version's section runs from its heading to the next release heading | **duplicate**: Heading-to-next-heading extraction is asserted again by the exact-match test, which compares the full section body of a middle release and goes red if the section boundary moves. | changelog.test.ts > release notes from the CHANGELOG > a heading matches its version exactly, never a prerelease or a longer number |
| a colon may follow the version, and still only its exact version matches | **duplicate**: The real CHANGELOG headings use a colon, so dropping colon support fails the shipped-version test; exact-version matching is asserted separately. | release notes from the CHANGELOG > the version the launch shim declares has its CHANGELOG section |

### tools/release/test/dist.test.ts

| Test | Why it went | What still covers it |
|---|---|---|
| is the asset set, in the order it was staged | **duplicate**: Only extra claim is manifest order, which no one would change or notice; asset-set parsing is exercised by accept's coverage check. | release accept > an unmutated bundle passes every leg above and reds on the SBOM |
| a bundle that is exactly the published set passes | **duplicate**: The exact-published-set bundle passes with no problem; the positive-control test already asserts enumerationProblem returns null for a dispositioned bundle, so this adds no separate failure mode. | dist.test.ts > the dist enumeration > a substantive reason that MENTIONS a placeholder word still dispositions (positive control) |

### tools/release/test/downloads-worker.test.ts

| Test | Why it went | What still covers it |
|---|---|---|
| a version's file is served as published and cached as immutable | **duplicate**: The publish test serves a published jar through the same worker and asserts the same immutable header; the resume test asserts the bytes. | publish-downloads.test.ts > a published file is served cached for good, and the list as JSON never cached |
| /releases.json is the published list, never cached | **duplicate**: The publish test asserts releases.json is no-cache and JSON; other publish tests parse the served list's tags. | publish-downloads.test.ts > a published file is served cached for good, and the list as JSON never cached |
| a range answers exactly its bytes, whatever chunks the file arrives in | **duplicate**: The worker buffers with native arrayBuffer, so chunking is not product logic; explicit ranges already assert exact bytes and offsets. | the rest of splice.torad.ai > answers a byte range of a site file, as Safari asks for the film |

### tools/release/test/install-boot-canary.test.ts

| Test | Why it went | What still covers it |
|---|---|---|
| a passing candidate replaces the live pair and keeps the prior release as previous | **duplicate**: Its assertions (live jar is 9.9.9 with new bytes, previous is 9.8.0) repeat the exit-2 install test, which checks the same state after the same install flow. | install-boot-canary.test.ts > a jar from before check-boot exits 2 and installs as before |

### tools/release/test/install-downloads.test.ts

| Test | Why it went | What still covers it |
|---|---|---|
| piped installation verifies the runtime without waiting for input | **duplicate**: It only checks that a piped install prints Verifying seatd without the seatd-pipe prompt, which the piped-into-bash test asserts with the same strings. | install-downloads.test.ts > a script piped into bash verifies seatd even with terminal output |
| a default install takes the newest stable release from /latest | **duplicate**: The per-platform test asserts the exact /latest URL list, so a broken default /latest path fails there too. | install-downloads.test.ts > a release that lists this platform's jar is installed from it, not from the jar of all four |
| a pinned prerelease SPLICE_VERSION takes every file from that version's folder | **duplicate**: A prerelease tag is only a longer string through the same pinned-folder concatenation that the stable pinned test already checks by exact URL. | install-downloads.test.ts > a pinned stable SPLICE_VERSION takes every file from that version's folder |
| a default install asks github.com for nothing | **duplicate**: Its github.com check is implied by the exact URL-list assertions, which admit no host other than splice.torad.ai. | install-downloads.test.ts > a release that lists this platform's jar is installed from it, not from the jar of all four |
| a pinned install asks github.com for nothing | **duplicate**: Its github.com check is implied by the pinned stable test's exact URL-list assertion, which admits no host other than splice.torad.ai. | install-downloads.test.ts > a pinned stable SPLICE_VERSION takes every file from that version's folder |

### tools/release/test/install-lock.test.ts

| Test | Why it went | What still covers it |
|---|---|---|
| an upgrade is refused while an installer holds the lock | **duplicate**: It only asserts the JDK's FileChannel.tryLock returns BUSY on a lock the installer holds, and the second-installer test already proves the installer holds that lock. | install-lock.test.ts > two installers > the second is refused while the first is midway, and neither disturbs the other |
| an install that failed lets go of the lock | **duplicate**: The release-after-finish test already proves a later install is not refused once the first has ended, which is the lock-release behaviour this one checks. | install-lock.test.ts > two installers > the shared lock stays held through seatd preparation and releases once it finishes |
| no perl is said before anything is downloaded or changed | **duplicate**: Its only extra check is that the message contains perl, which the unsupported-perl test's stop-before-change assertions cover with a stricter tree comparison. | install-lock.test.ts > a machine whose perl cannot take the lock > a perl that says the platform is unsupported stops the install before it changes anything |

### tools/release/test/install-provenance.test.ts

| Test | Why it went | What still covers it |
|---|---|---|
| `installs cleanly on sha256sums.txt match and never calls gh (${gh})` | **duplicate**: install.sh contains no gh call at all, and the signed-in tampered test already asserts gh is never invoked during the same verification. | install-provenance.test.ts > a tampered sha256sums.txt refuses without calling gh (signed-in) |

### tools/release/test/install-publication.test.ts

| Test | Why it went | What still covers it |
|---|---|---|
| a failure restores the hub pair beside the jar | **duplicate**: The partial-move test fails the same hub pair restore path and also asserts the full tree matches its prior state, so the single-failure restore is already covered. | install-publication.test.ts > a partial hub pair move failure followed by a later failure still restores both previous hub binaries |
| a rebuilt release saves the build it replaces for rollback and leaves no folder aside | **duplicate**: The repeated-rebuild test already asserts the rebuilt release's rollback slot holds the replaced build and that no staging folders remain. | install-publication.test.ts > repeated rebuilt releases prune older rollback slots and keep only current and previous |

### tools/release/test/install-shim-pairing.test.ts

| Test | Why it went | What still covers it |
|---|---|---|
| a sibling launcher that pairs is the one installed | **duplicate**: Dropping the sibling candidate also fails the fresh install test, which asserts the sibling launcher's exact bytes are installed. | install-publication.test.ts > a fresh install makes one whole folder current and leaves nothing else |

### tools/release/test/launcher-rollback.test.ts

| Test | Why it went | What still covers it |
|---|---|---|
| after rollback a failing previous release is not swapped back and forth | **duplicate**: With previous removed, further crashes never roll back again; the no-previous test starts from that same state and asserts the same current link, unchanged jar and no state file. | launcher-rollback.test.ts > splice-launch crash-loop rollback > no previous release: crashes stay bounded and the warning names systemd backoff |

### tools/release/test/launcher.test.ts

| Test | Why it went | What still covers it |
|---|---|---|
| the shipped shim is where the build stages it from, and carries both markers | **duplicate**: Its existence check is subsumed: a missing or marker-less shim makes the rehearsal of every arm return a problem, which that arm test fails on. | launcher.test.ts > the launch shim > every arm passes against the shipped shim |
| the rehearsal covers every selector and launch path | **restates-source**: It asserts ARM_NAMES.length is literally 48 and that named arm strings exist in the list, so it only goes red when someone edits that list on purpose; a dropped arm changes no user-visible behaviour. |  |

### tools/release/test/promote.test.ts

| Test | Why it went | What still covers it |
|---|---|---|
| the help line says merging publishes straight to splice.torad.ai/download | **restates-source**: It checks the usage string contains and omits literal phrases copied from promote's own help text, so it only fails when that text is edited on purpose. |  |

### tools/release/test/publish-s3.test.ts

| Test | Why it went | What still covers it |
|---|---|---|
| a bucket with no list yet reads as no release, and a second publish adds to the list | **duplicate**: First publish into an empty bucket and the list landing last are already asserted by the 300 MiB test; the second-publish list check repeats publish-downloads beta listing. | publish-s3.test.ts > release publish through R2's S3 API > a jar over 300 MiB is published byte for byte, and the list lands after every file |

### tools/release/test/verify.test.ts

| Test | Why it went | What still covers it |
|---|---|---|
| package.json's release scripts are these verbs | **restates-source**: Compares package.json script strings to the same literals; it goes red only when someone edits those script lines on purpose. |  |
| the release workflow stages through the Gradle task and accepts through this CLI | **duplicate**: Greps release.yml for the stage command and the accept line; the parsed workflow tests already pin both, and the measured run showed it redundant. | workflow.test.ts > release.yml, parsed > the workflow spells the gated stage command exactly once, as text as well as parsed |
| the staging task and its ONE asset list live in the app build | **restates-source**: Checks that build.gradle.kts contains literal strings like tasks.register and listOf; it only fails when those source lines are edited on purpose. |  |
| the shim the build stages is the shim every reader resolves | **duplicate**: Asserts only that the staged splice-launch file exists; every launcher and install test that runs the shim fails first if it is missing. | launcher.test.ts |

### tools/release/test/website.test.ts

| Test | Why it went | What still covers it |
|---|---|---|
| the build writes the page | **duplicate**: Only checks the build exit code and that the page contains an html tag; an empty or missing page already fails the keep-list and file-on-host tests. | website.test.ts > splice.torad.ai's website > every command, path, question and control the page offered before is still on it |
| the open-source page offers installation and source without a sales pitch | **restates-source**: Asserts literal link hrefs and the words Install Splice and contact sales against the page copy; it fails only when someone edits that marketing line on purpose. |  |
| personal and hosted paths explain account limits and routing before the tour | **restates-source**: Regex-matches marketing wording such as personal subscription and provider API keys in the page copy; it fails only when someone rewrites those sentences on purpose. |  |
| the model picker explains both the billing label and the illustrated amount | **restates-source**: Matches the billing label and estimate sentence in the picker's copy; it fails only when someone rewords that text on purpose, not when the feature breaks. |  |

### tools/release/test/workflow.test.ts

| Test | Why it went | What still covers it |
|---|---|---|
| re-introducing softprops/action-gh-release fails | **removed-feature**: Only checks that a reintroduced softprops/action-gh-release step is rejected, which is a removed feature staying removed; the active parsed legs already cover publish job rules. |  |

### tools/release/test/zip.test.ts

| Test | Why it went | What still covers it |
|---|---|---|
| the real staged jar, when one is staged: the sidecar is the file beside it | **duplicate**: Passes silently when no staged jar exists, and when one does it re-reads a sidecar that the STORED and DEFLATED synthetic-archive test already exercises. | zip.test.ts > zipEntry > reads a STORED entry and a DEFLATED one out of the same archive |
