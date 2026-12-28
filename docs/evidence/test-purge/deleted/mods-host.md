# Deleted tests: mods-host (2)

### mods/host/test/host.test.ts

| Test | Why it went | What still covers it |
|---|---|---|
| an empty tsconfig above the mod, as Splice writes it, stops the alias lookup | **duplicate**: Its Cannot-find-package assertion is a side effect of the same empty-tsconfig setup whose outside-folder refusal the covering test asserts, so a change that breaks the alias lookup is caught there. | host.test.ts > a tsconfig alias or a node_modules folder above the mod cannot bring in code from outside |
| at most 16 requests run at once, and a slot frees when its handler returns | **duplicate**: The neighbouring test refuses the 17th request and admits one once handlers return. | host.test.ts > a caller that gave up on a request does not free its slot while the handler still runs |
