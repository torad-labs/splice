# Deleted tests: tools-codemode-parity (29)

### tools/codemode-parity/current-api-values.test.ts

| Test | Why it went | What still covers it |
|---|---|---|
| an uncompared sibling cannot inherit a typed image witness | **duplicate**: Measured redundant: the uncompared-sibling case only re-checks image witness binding that the flattened-image test already asserts, and no user, client or operator sees it. | current-api-values.test.ts > flattened image reference fields bind only the uniquely serialized untagged variant |
| a differing candidate image rejects the source observation | **duplicate**: Measured redundant: a differing candidate image rejecting the observation is a parity-tool refusal already exercised by the image-binding test, with no user-visible behaviour of its own. | current-api-values.test.ts > flattened image reference fields bind only the uniquely serialized untagged variant |

### tools/codemode-parity/current-client-profile.test.ts

| Test | Why it went | What still covers it |
|---|---|---|
| a macro-only inventoried file retains its generated entry audit without a named function witness | **duplicate**: Measured redundant; it only re-asserts generatedMacroBodies length for a macro-only file, which the getter test already checks through the same counter path. | current-client-profile.test.ts > an exact generated macro body is audited while the positively entered named getter keeps its witness |
| unmatched actual named bodies still fail instead of borrowing an unrelated macro or nearest function | **duplicate**: The unmapped-body failure is the same assertion and message in the closure test. | current-client-profile.test.ts > a closure outside both, or in one that belongs to no function, still has no mapping |

### tools/codemode-parity/current-compiler-driver.test.ts

| Test | Why it went | What still covers it |
|---|---|---|
| dynamic and generic dispatch retain their compiler targets as unresolved debt | **duplicate**: The bindings test asserts dynamic calls stay unresolved and generic calls are recorded. | current-compiler-bindings.test.ts > dynamic calls retain the trait fact but cannot certify a concrete target |

### tools/codemode-parity/current-compiler-integration.test.ts

| Test | Why it went | What still covers it |
|---|---|---|
| a constructor kind cannot bind a method body or hide known project source debt | **duplicate**: Measured redundant; it checks the same retained-required-source and unresolved-debt outcome as the unknown-namespace test, differing only in the kind string, which that test does not vary. | current-compiler-integration.test.ts > an unknown compiler namespace retains its known project source as unresolved debt |

### tools/codemode-parity/current-compiler-scope.test.ts

| Test | Why it went | What still covers it |
|---|---|---|
| an exact unstaged project target requests its immutable file before any AST binding is granted | **duplicate**: Measured redundant; the unstaged-before-binding check repeats the integration test that drives the same unstaged status and immutable file request. | current-compiler-integration.test.ts > an exact unstaged target names only its immutable file and remains unbound until extraction |
| reviewed constructor kinds still require the unique exact source start and compatible AST kind | **duplicate**: Measured redundant; its start-shift and wrong-kind refusals run the same exact-start and kind match as the nested-declaration test. | current-compiler-scope.test.ts > a nested or nearby declaration cannot inherit a compiler declaration with a different start or kind |

### tools/codemode-parity/current-declaration-context.test.ts

| Test | Why it went | What still covers it |
|---|---|---|
| a declaration with the same name does not inherit exact context | **duplicate**: Measured redundant; its id, hash and kind mismatch refusals repeat the exact-match path the alias context test already exercises. | current-declaration-context.test.ts > reviewed nonwire declarations > transparent future aliases and bodyless conversion signatures do not claim execution |

### tools/codemode-parity/current-effective-layout-context.test.ts

| Test | Why it went | What still covers it |
|---|---|---|
| all 62 selected bodies remain independent mandatory behavior | **duplicate**: Measured redundant; asserting the 31-member accepted set already fails if any of the 62 selected bodies receives layout context. | current-effective-layout-context.test.ts > exact effectively private Rust layout context > only the 31 reviewed nonwire members receive representation context |
| removing any one of the 62 bodies refuses layout context | **duplicate**: Measured redundant; removing a selected body is the same selected-body-set integrity refusal that the hash-mutation test already covers. | current-effective-layout-context.test.ts > exact effectively private Rust layout context > mutating any selected body hash or excluding its selected scope refuses context |
| unknown declarations and same-named serialized DTO fields never inherit layout context | **duplicate**: Unapproved units here also fall outside every owner; refusal of unapproved members is asserted nearby. | current-effective-layout-context.test.ts > a function cannot masquerade as an approved layout member |

### tools/codemode-parity/current-foreign-scope.test.ts

| Test | Why it went | What still covers it |
|---|---|---|
| a library and binary root cannot shadow a public reexport | **duplicate**: The adversary test covers lib/main root collision with a stronger same-named type. | current-resolver-adversaries.test.ts > a binary's same-named type cannot satisfy a reference to the package library |
| serde follows its payload schema without serializing an incidental runtime trait | **duplicate**: Measured redundant; its uncalled trait method staying foreign-context is the same negative case the receiver dispatch test asserts. | current-foreign-scope.test.ts > receiver dispatch follows inherited trait methods |
| calling CodeMode does not make an unrelated application entrypoint part of the CodeMode API | **duplicate**: Measured redundant; the unrelated protocol entrypoint staying foreign-context is asserted by the session-startup analytics test with the same shape. | current-foreign-scope.test.ts > session startup mentioning CodeMode cannot pull unrelated analytics into the API closure |
| an application telemetry seed is outside the API but its actually called helper stays required | **duplicate**: Assertions hold even without the telemetry boundary; called-helper selection is asserted elsewhere. | current-foreign-scope.test.ts > a generic consumer becomes required when an actual CodeMode root calls it |

### tools/codemode-parity/current-project-references.test.ts

| Test | Why it went | What still covers it |
|---|---|---|
| discovering a same-named declaration never resolves a nonexistent qualified module | **duplicate**: Measured redundant; the nonexistent qualified-module diagnostic is the same missing-project-path blocking refusal the unresolved-import test asserts. | current-foreign-scope.test.ts > unresolved project imports produce blocking diagnostics |

### tools/codemode-parity/current-reached-through.test.ts

| Test | Why it went | What still covers it |
|---|---|---|
| a unit counts as behind an entry function only when every route to it passes through that function | **duplicate**: It checks the same every-route-to-entry rule that the shared-unit test asserts with onlyThrough true and false, so no new failure is caught. | current-reached-through.test.ts > a unit shared by two features counts only when the record names both |

### tools/codemode-parity/current-resolver-adversaries.test.ts

| Test | Why it went | What still covers it |
|---|---|---|
| a called nested function remains an explicit behavioral obligation | **duplicate**: A stronger test requires a called nested helper, including shadowing and uncalled siblings. | current-foreign-scope.test.ts > a called local helper shadows the global helper while an uncalled local body stays outside the closure |

### tools/codemode-parity/current-witness-guards.test.ts

| Test | Why it went | What still covers it |
|---|---|---|
| active gRPC client functions cannot be waived as transport context | **duplicate**: The real-inventory test asserts an active grpc_session function gets no context reason. | current-qualification.test.ts > remote-endpoint context depends on the exact core host selection and cannot exclude the transport Splice's host uses |

### tools/codemode-parity/qualification.test.ts

| Test | Why it went | What still covers it |
|---|---|---|
| two-smoke subset can never imply 24-family qualification | **duplicate**: Its two-case subset fails through the same inventory finding message as removing one required case, so it adds no distinct failure. | qualification.test.ts > qualification guard negative probes (not product parity) > remove a required case |
| accepts both original items followed by their actual distinct completed outputs | **duplicate**: The out-of-order accept runs assertNativeBatch on a valid batch. | qualification.test.ts > accepts completed item one while item zero remains incomplete |
| rejects absent second output even when its marker appears in source | **duplicate**: A missing second output fails regardless; actual-output checking is asserted by the lookalike test. | qualification.test.ts > rejects serialized marker lookalikes instead of actual executed output |
| rejects blocking the completed item's real effect behind its incomplete sibling | **duplicate**: callbackTimes=3100 already fails the Read effect-file match, so it never isolates the sibling-blocking assertion. | qualification.test.ts > rejects a second script without its own actual Read callback and accepted file result |
| rejects reconstructing model history in item-index order | **duplicate**: Same input swap, rejected by the shared batch assertion. | qualification.test.ts > rejects interleaved originals and outputs or duplicated batch items |
| a valid location pointer cannot qualify an asserted PASS receipt | **duplicate**: It asserts the same structuralFindings result, malformed qualification receipt, for a pass:true receipt that the malformed-receipts test already checks directly. | qualification.test.ts > qualification guard negative probes (not product parity) > malformed receipts fail closed |
| accepts literal non-JSON callback stdout in completed model output | **duplicate**: The batch accept path calls assertAcceptedCallbackText on literal accepted stdout. | qualification.test.ts > accepts completed item one while item zero remains incomplete |

### tools/codemode-parity/replay-ownership.test.ts

| Test | Why it went | What still covers it |
|---|---|---|
| rejects the ce1 unknown-reasoning-as-owned observation | **duplicate**: The same classification equality rejects a wrong value in the malformed-cases test. | replay-ownership.test.ts > rejects missing cases, malformed schemas and manually asserted PASS fields |

### tools/codemode-parity/unaccepted-clear.test.ts

| Test | Why it went | What still covers it |
|---|---|---|
| accepts an actual unknown clear pair preserved upstream with the durable branch retained | **duplicate**: assertClearedResults first runs assertUnacceptedClear on a valid observation. | unaccepted-clear.test.ts > a verified clear posts the client's changed result while retaining the original native branch |
