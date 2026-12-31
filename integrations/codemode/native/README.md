The native code-mode runtime loads only the artifact embedded by `stageNativeCodeModeHost`.
It never discovers Codex through PATH or a local Codex installation. Each platform holds
`host.properties`, which pins the release archive (`origin`, `archiveSha256`) and the executable in it
(`sha256`). The task downloads each archive once per machine into
`<Gradle user home>/splice-code-mode-host/`, verifies both checksums and packages the executable gzipped,
so only the first build needs the network. The runtime verifies the executable again before execution.
The runtime connects through `grpc+stdio://`. Its vendored protobuf schema and checked
descriptor come from the same official source revision as the packaged hosts.

All four payloads come from official Codex standalone 0.179.0 GitHub release archives.
Each archive was verified against GitHub's published SHA-256 before extraction; both the
archive and executable identities are pinned in `host.properties`. The Linux amd64 binary
is byte-identical to the 0.179.0 reference host in `tools/codemode-parity/current-reference.json`. The release's annotated tag resolves to
`def35dcf1e9d26e96d542cbe87d9db15d088cb6b`, the protocol source used for this upgrade.

Both Linux binaries passed `cosign verify-blob` using their official release Sigstore bundles,
the exact `rust-release.yml@refs/tags/rust-v0.179.0` certificate identity, GitHub's OIDC issuer,
and the expected source commit. These are source-bound blob signatures, not SLSA build attestations.
For macOS and Windows, the corresponding source-built binaries were downloaded from the
[successful official release workflow](https://github.com/openai/codex/actions/runs/50157277748),
whose recorded head SHA is the same commit. The GitHub-published digest of each Actions ZIP
was verified before extraction, and the extracted host SHA-256 equals its release executable.
macOS uses artifact `17170904854` (`aarch64-apple-darwin-signed-binaries`); Windows uses artifact
`17168970279` (`python-runtime-wheel-x86_64-pc-windows-msvc`). The Windows host was extracted
from that artifact's wheel. Platform code signatures were not independently revalidated on Linux.

| Platform | Executable SHA-256 |
|---|---|
| linux-amd64 | `f7d8d2508f4c757b712ba736579b95d3249b602245136760cd95770cd21d9fec` |
| linux-aarch64 | `daaa67b565c1e8480b94f6f23565c1d7e4cb349f11cb8f63fff37f8cee8e6e84` |
| darwin-aarch64 | `688664cd7a94fd10e14f5620356fef2114141ddd419e0da50c7d6aacffd332cf` |
| windows-amd64 | `99dda69333934211bbe36af14bd281dfd9627f82926bb383dd48d40758217cfa` |

The supported release target inventory remains linux-amd64, linux-aarch64,
darwin-aarch64, and windows-amd64. Local builds package their host target. All-platform
and hosted builds package all four verified payloads. Missing targets fail the build;
it cannot quietly substitute an installed CLI or ship only one platform.

Upstream Codex is Apache-2.0 licensed; its repository license is included beside the payloads.
