// splice setup on the prompt toolkit. Headless topology is the
// captured first-run no-plan oracle; declining confirm writes nothing. Plans tick
// from AddProfiles and install through AddCommand. Nov 30, 2026 (0.7.0): heads are not supported, so a plan is a
// provider: these tests seed providers-only files, the close names each provider, and the test that setup retired each
// plan's command was deleted with the retire step.
package splice.setup.wizard

import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Nested
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import splice.core.config.UserHome
import splice.core.terminal.CliPalette
import splice.core.terminal.ColorDepth
import splice.core.topology.AuthConfig
import splice.core.topology.ClaudeWrapperConfig
import splice.core.topology.Dialect
import splice.core.topology.HeadConfig
import splice.core.topology.ProviderConfig
import splice.core.topology.Topology
import splice.core.util.EnvReader
import splice.daemonclient.gateway.GatewayLineup
import splice.daemonclient.gateway.GatewayProvider
import splice.daemonclient.gateway.GatewayReadiness
import splice.desktop.seatd.SeatdAdvice
import splice.lifecycle.seatd.RuntimeFixture
import splice.onboarding.AddProfiles
import splice.onboarding.DaemonRestart
import splice.setup.TestHost
import splice.storage.config.DeprecatedHeads
import splice.terminal.ConfirmPrompt
import splice.terminal.MultiSelectOutcome
import splice.terminal.Spinner
import splice.terminal.WizardFrame
import splice.topology.TopologyLoader
import java.io.ByteArrayOutputStream
import java.io.PrintStream
import java.nio.file.Files
import java.nio.file.Path

class SetupCommandTest {

    @Test
    fun `MCP backups follow the daemon state root rather than the invoking process`(@TempDir home: Path) {
        val selected = home.resolve("selected")
        val config = home.resolve("splice.toml")
        val original = "[daemon]\nstate_dir = '$selected'\n"
        Files.writeString(config, original)
        val env = EnvReader { name -> home.toString().takeIf { name == "HOME" } }
        val setup = SetupMcpShare(SetupPrompts(TestHost.err), env = env)
        assertTrue(setup.save(config, McpSetupAnswer(share = true)))
        assertEquals(true, TopologyLoader.read(config).daemon.mcpShare)
        val backup = Files.list(selected.resolve("config-backups")).use { it.toList().single() }
        assertEquals(original, Files.readString(backup))
    }

    @Test
    fun `headless setup writes the captured no-plan topology`(@TempDir home: Path) {
        val topology = withHome(home) {
            seedShim(home)
            runBlocking {
                SetupCommand(
                    TestHost.host,
                    EnvReader(System::getenv),
                    loginHead = NO_REAL_LOGIN,
                    effects = SetupEffects(TestHost.host, EnvReader(System::getenv), add = NOTHING_TICKED),
                ).setup()
            }
            Files.readString(home.resolve(".config").resolve("splice").resolve("splice.toml"))
        }
        assertEquals(HEADLESS_ORACLE, topology)
    }

    @Test
    fun `setup with no providers skips Desktop question and does not claim You are set`(@TempDir home: Path) {
        val out = StringBuilder()
        val questions = mutableListOf<String>()
        val desktopOff = splice.setup.capability.DesktopFacts(
            Path.of("/usr/bin/claude-desktop"),
            splice.desktop.setup.DesktopMode.OFF,
            sideBySideCli = false,
            sideBySideApp = false,
        )
        val caps = splice.setup.capability.Capabilities(
            desktopOff,
            splice.setup.capability.HarnessFacts(null, null, geminiShim = false, synced = emptySet()),
            splice.setup.capability.HubFacts(linux = true, on = false, systemd = false),
            autoUpdate = false,
        )
        var installed = true
        withHome(home) {
            seedShim(home)
            runBlocking {
                val prompts = SetupPrompts(
                    TestHost.err,
                    frame = WizardFrame(
                        out,
                        ConfirmPrompt { q, d ->
                            questions += q
                            d || q.startsWith("Continue without connecting")
                        },
                    ),
                    pickHeads = HeadPicker { _, _ -> MultiSelectOutcome.Chosen(emptyList()) },
                    pickLaunchers = HeadPicker { _, _ -> MultiSelectOutcome.Chosen(emptyList()) },
                    pickMcpHarnesses = HeadPicker { _, _ -> MultiSelectOutcome.Chosen(emptyList()) },
                    spinner = Spinner(tty = false),
                    hasConsole = { true },
                )
                val facts = SetupFacts(emptySet(), emptySet(), openRouterKey = false, daemonUp = false, caps)
                installed = SetupCommand(
                    TestHost.host,
                    EnvReader(System::getenv),
                    loginHead = NO_REAL_LOGIN,
                    prompts = prompts,
                    detect = { facts },
                    effects = SetupEffects(TestHost.host, EnvReader(System::getenv), add = NOTHING_TICKED),
                ).setup()
            }
        }
        assertFalse(installed, "a setup that connected no provider must not report success")
        assertFalse(questions.any { "Claude Desktop" in it }, "must not offer Desktop before a provider: $questions")
        assertFalse("You're set." in out, out.toString())
        assertTrue("No provider configured yet" in out, out.toString())
    }

    @Test
    fun `declining confirm leaves the topology file absent`(@TempDir home: Path) {
        val path = home.resolve(".config").resolve("splice").resolve("splice.toml")
        var asked = 0
        withHome(home) {
            seedShim(home)
            runBlocking {
                SetupCommand(
                    TestHost.host,
                    EnvReader(System::getenv),
                    prompts = SetupPrompts(
                        TestHost.err,
                        frame = WizardFrame(
                            out = StringBuilder(),
                            ask = ConfirmPrompt { question, _ ->
                                if (question == "Install now?") asked += 1
                                false
                            },
                        ),
                        spinner = Spinner(StringBuilder(), tty = false),
                    ),
                    loginHead = NO_REAL_LOGIN,
                    effects = SetupEffects(TestHost.host, EnvReader(System::getenv)),
                    detect = { emptyFacts() },
                ).setup()
            }
        }
        assertEquals(1, asked, "Install now? must be asked once")
        assertFalse(Files.exists(path), "declined confirm must write nothing")
    }

    @Test
    fun `a starter offers diagnostics without recommending an empty gateway`(@TempDir home: Path) {
        var checkups = 0
        val log = captureStdout {
            withHome(home) {
                seedShim(home)
                runBlocking {
                    SetupCommand(
                        TestHost.host,
                        EnvReader(System::getenv),
                        loginHead = NO_REAL_LOGIN,
                        effects = SetupEffects(
                            TestHost.host,
                            EnvReader(System::getenv),
                            add = object : ProfileAdd {
                                override suspend fun invoke(name: String): Boolean = error("nothing is ticked")

                                override fun checkup(env: EnvReader) {
                                    checkups++
                                }
                            },
                        ),
                    ).setup()
                }
            }
        }
        // Pinned by COMMAND, not by label. The 2026-09-22 redesign dropped the Launch/Dashboard/
        // Status/Checkup labels — the operator reads the command itself now — and the old arm failed
        // on the wording while the real regression it should catch is an AFFORDANCE going missing.
        assertTrue("splice status" in log, log)
        assertTrue("splice doctor" in log, log)
        assertTrue("splice setup --update" in log, log)
        assertFalse("splice dashboard" in log, "the console was removed on Oct 7, 2026: $log")
        assertTrue("anything wrong prints its fix" in log)
        val hero = log.lines().first { it.startsWith("      ") && it.isNotBlank() }.trim()
        assertEquals("splice setup", hero, log)
        assertFalse(Files.exists(home.resolve(".claude/settings.json")), "default ~/.claude/settings.json untouched")
        assertFalse(Files.exists(home.resolve(".claude/commands/login.md")), "default /login untouched")
        assertFalse(Files.exists(home.resolve(".local/bin/claude")), "default claude binary untouched")
        assertEquals(1, checkups, "the doctor runs once with no plan connected too")
    }

    // Nov 23, 2026: the hero is the launch command and each ready plan is named by what to type in `claude`. Nov 30,
    // 2026: a plan is a provider, so this test's topology holds providers alone and the selector is the gateway's.
    @Test
    fun `the close never calls a plan ready that has no credential`(@TempDir tmp: Path) {
        // Readiness is the predicate `splice status` uses: an api-key provider with no key is not ready, and the fix
        // for any provider missing a credential is `splice login <key>`.
        val tokens = Files.writeString(tmp.resolve("kimi-auth.json"), "{}")
        // The keyless provider FIRST, so a readiness check that misses it is named ready.
        val topology = Topology(
            providers = linkedMapOf(
                "openrouter" to ProviderConfig(
                    Dialect.OPENAI_CHAT,
                    "https://example.invalid",
                    AuthConfig("api-key", env = CLOSE_KEY),
                    pinnedModel = "test-model",
                ),
                "kimi" to ProviderConfig(
                    Dialect.ANTHROPIC_PASSTHROUGH,
                    "https://example.invalid",
                    AuthConfig("kimi-oauth", file = tokens.toString()),
                    pinnedModel = "test-model",
                ),
            ),
        )
        val log = captureStdout {
            SetupSignIn(NO_REAL_LOGIN, EnvReader { null }, TestHost.out, CliPalette(ColorDepth.NONE)).printNextSteps(
                topology,
                GatewayReadiness(topology, GatewayLineup(listOf(GatewayProvider("kimi", servedModels = 1)))),
            )
        }
        val hero = log.lines().first { it.startsWith("      ") && it.isNotBlank() }.trim()
        assertEquals("splice launch claude", hero, "the hero is the command that runs claude on splice: $log")
        val inClaude = log.lines().single { "in claude" in it }
        assertTrue("/model claude-kimi--test-model" in inClaude, "a ready plan is named by its selector: $log")
        assertTrue("splice login openrouter" in log, "the keyless provider must name the command that fixes it: $log")
        assertEquals(1, Regex("/model ").findAll(inClaude).count(), "a keyless provider is not ready: $log")
    }

    @Test
    fun `setup and deprecation hints never offer the first-model sentinel as a selector`(@TempDir tmp: Path) {
        val bin = Files.createDirectory(tmp.resolve("bin"))
        Files.createSymbolicLink(bin.resolve("claude-dynamic"), tmp.resolve("splice-launch"))
        Files.createSymbolicLink(bin.resolve("claude-fixed"), tmp.resolve("splice-launch"))
        val topology = Topology(
            providers = mapOf(
                "box" to ProviderConfig(
                    Dialect.OPENAI_CHAT,
                    "https://example.invalid",
                    AuthConfig("api-key", env = CLOSE_KEY),
                ),
            ),
            heads = linkedMapOf(
                "dynamic" to closeHead("box", "claude-dynamic").copy(pinnedModel = "@first"),
                "fixed" to closeHead("box", "claude-fixed").copy(modelSlots = mapOf("opus" to "@first")),
            ),
        )
        val env = EnvReader { name ->
            when (name) {
                "SPLICE_BIN_DIR" -> bin.toString()
                CLOSE_KEY -> "fixture-key"
                else -> null
            }
        }
        val box = topology.providers.getValue("box")
        val plans = Topology(
            providers = linkedMapOf(
                "dynamic" to box.copy(pinnedModel = "@first"),
                "fixed" to box.copy(pinnedModel = "m"),
            ),
        )
        val setup = captureStdout {
            SetupSignIn(NO_REAL_LOGIN, env, TestHost.out, CliPalette(ColorDepth.NONE)).printNextSteps(
                plans,
                GatewayReadiness(
                    plans,
                    GatewayLineup(plans.providers.keys.map { GatewayProvider(it, servedModels = 1) }),
                ),
            )
        }
        val notices = DeprecatedHeads(topology, env).all(onGateway = true).associateBy { it.command }
        assertFalse("@first" in setup, setup)
        assertTrue("/model claude-fixed--m" in setup, setup)
        assertTrue("type `/model`" in notices.getValue("claude-dynamic").text)
        assertTrue("/model test--test-model" in notices.getValue("claude-fixed").text)
    }

    private fun closeHead(provider: String, command: String) = HeadConfig(
        provider = provider,
        port = 3099,
        discoveryPrefix = "test--",
        pinnedModel = "test-model",
        claude = ClaudeWrapperConfig(command = command),
    )

    // Operator ruling, 2026-09-26: no disclaimer anywhere. The walk says where the sign-in lands, nothing more.
    @Test
    fun `sign-in walk names its own credential file and prints no disclaimer`(@TempDir home: Path) {
        val log = captureStdout {
            withHome(home) {
                seedOauthTopology(home)
                val topology = TopologyLoader.loadOrMaterialize(TopologyLoader.configPath())
                runBlocking {
                    SetupSignIn(HeadSignIn { true }, EnvReader(System::getenv), TestHost.out).signInPending(topology)
                }
            }
        }
        assertFalse(log.contains("unofficial", ignoreCase = true), log)
        assertFalse(log.contains("own risk", ignoreCase = true), log)
        assertTrue("own credential file" in log, log)
    }

    @Test
    fun `setup on a providers-only file offers each provider's sign-in, by its key`(@TempDir home: Path) {
        val signedIn = mutableListOf<String>()
        val log = captureStdout {
            withHome(home) {
                seedShim(home)
                seedOauthTopology(home, extra = GROK_PROVIDER)
                runBlocking {
                    SetupCommand(
                        TestHost.host,
                        EnvReader(System::getenv),
                        prompts = promptsDecliningSeatd,
                        loginHead = { key ->
                            signedIn += key
                            true
                        },
                        effects = SetupEffects(TestHost.host, EnvReader(System::getenv), add = NOTHING_TICKED),
                    ).setup()
                }
            }
        }
        assertEquals(listOf("codex", "grok"), signedIn, log)
    }

    @Test
    fun `unattended setup leaves pending OAuth for explicit login`(@TempDir home: Path) {
        val log = captureStdout {
            withHome(home) {
                seedShim(home)
                seedOauthTopology(home)
                val installed = runBlocking {
                    SetupCommand(
                        TestHost.host,
                        EnvReader(System::getenv),
                        prompts = SetupPrompts(TestHost.err, hasConsole = { false }, spinner = Spinner(tty = false)),
                        loginHead = { error("an unattended installation cannot authorize an OAuth login") },
                        effects = SetupEffects(TestHost.host, EnvReader(System::getenv), add = NOTHING_TICKED),
                    ).setup()
                }
                assertTrue(installed)
            }
        }
        assertTrue("splice login codex" in log, log)
    }

    @Test
    fun `declining confirm leaves a seeded topology byte-identical`(@TempDir home: Path) {
        withHome(home) {
            seedShim(home)
            seedOauthTopology(home)
            val path = home.resolve(".config").resolve("splice").resolve("splice.toml")
            val before = Files.readString(path)
            runBlocking {
                SetupCommand(
                    TestHost.host,
                    EnvReader(System::getenv),
                    prompts = SetupPrompts(
                        TestHost.err,
                        frame = WizardFrame(
                            out = StringBuilder(),
                            ask = ConfirmPrompt { _, _ -> false },
                        ),
                        spinner = Spinner(StringBuilder(), tty = false),
                    ),
                    loginHead = NO_REAL_LOGIN,
                    effects = SetupEffects(TestHost.host, EnvReader(System::getenv)),
                    detect = { emptyFacts() },
                ).setup()
            }
            assertEquals(before, Files.readString(path))
        }
    }

    @Test
    fun `leaving the list of plans with Escape ends setup and writes no topology`(@TempDir home: Path) {
        val path = home.resolve(".config").resolve("splice").resolve("splice.toml")
        val ok = withHome(home) {
            seedShim(home)
            runBlocking {
                SetupCommand(
                    TestHost.host,
                    EnvReader(System::getenv),
                    prompts = SetupPrompts(
                        TestHost.err,
                        frame = WizardFrame(out = StringBuilder(), ask = ConfirmPrompt { _, d -> d }),
                        pickHeads = HeadPicker { _, _ -> MultiSelectOutcome.Cancelled },
                        spinner = Spinner(StringBuilder(), tty = false),
                    ),
                    loginHead = NO_REAL_LOGIN,
                    effects = SetupEffects(TestHost.host, EnvReader(System::getenv)),
                    detect = { emptyFacts() },
                ).setup()
            }
        }
        assertTrue(ok)
        assertFalse(Files.exists(path))
    }

    /** What setup does about `claude` (side-by-side-launchers): it never wraps default `claude` and tells the user
     *  about `splice launch claude` and `splice launch claude-desktop`, optionally installing `claude-splice` and the
     *  OS Applications folder launcher when ticked in interactive mode. */
    @Nested
    inner class SideBySideSetup {
        @Test
        fun `setup never wraps default claude and names splice launch commands`(@TempDir home: Path) {
            val chrome = StringBuilder()
            val log = captureStdout {
                withHome(home) {
                    seedShim(home)
                    runBlocking {
                        SetupCommand(
                            TestHost.host,
                            EnvReader(System::getenv),
                            prompts = SetupPrompts(
                                TestHost.err,
                                frame = WizardFrame(out = chrome, ask = ConfirmPrompt { _, d -> d }),
                                spinner = Spinner(tty = false),
                            ),
                            loginHead = NO_REAL_LOGIN,
                            detect = { emptyFacts() },
                            effects = SetupEffects(
                                TestHost.host,
                                EnvReader(System::getenv),
                                add = ProfileAdd { error("nothing is ticked") },
                            ),
                        ).setup()
                    }
                }
            }
            val combined = chrome.toString() + "\n" + log
            assertFalse(
                Files.exists(home.resolve(".local").resolve("bin").resolve("claude")),
                "setup must never wrap default claude",
            )
            assertTrue("splice launch claude" in combined, combined)
            assertTrue("splice launch claude-desktop" in combined, combined)
        }

        private val shortcutsOnly = ConfirmPrompt { question, default ->
            when (question) {
                "Continue without connecting a local provider?" -> true
                "Install seatd?" -> false
                else -> default
            }
        }

        @Test
        fun `interactive setup installs ticked claude-splice and OS app launcher`(@TempDir home: Path) {
            val chrome = StringBuilder()
            withHome(home) {
                seedShim(home)
                runBlocking {
                    SetupCommand(
                        TestHost.host,
                        prompts = SetupPrompts(
                            TestHost.err,
                            frame = WizardFrame(out = chrome, ask = shortcutsOnly),
                            hasConsole = { true },
                            pickHeads = HeadPicker { _, _ -> MultiSelectOutcome.Chosen(emptyList()) },
                            pickLaunchers = HeadPicker { _, _ ->
                                MultiSelectOutcome.Chosen(listOf(OPT_CLI, OPT_DESKTOP_APP))
                            },
                            spinner = Spinner(tty = false),
                        ),
                        loginHead = NO_REAL_LOGIN,
                        detect = { emptyFacts() },
                        env = EnvReader { null },
                        effects = SetupEffects(
                            TestHost.host,
                            EnvReader(System::getenv),
                            add = ProfileAdd { error("nothing is ticked") },
                            launchers = SetupLaunchers(EnvReader { null }, osName = "Linux"),
                            desktop = DesktopEffects(
                                on = DesktopOn { false },
                                managed = splice.client.ManagedSettings(
                                    "Linux",
                                    platformDir = home.resolve("etc/claude-code"),
                                    policy = splice.client.PlatformPolicy("Linux"),
                                ),
                            ),
                        ),
                    ).setup()
                }
            }
            val cliLink = home.resolve(".local").resolve("bin").resolve("claude-splice")
            val desktopFile = home.resolve(".local").resolve("share").resolve("applications")
                .resolve("ai.torad.claude-splice.desktop")
            assertTrue(Files.isSymbolicLink(cliLink), "expected claude-splice symlink at $cliLink")
            assertTrue(Files.isRegularFile(desktopFile), "expected desktop file at $desktopFile: $chrome")
            assertTrue(Files.readString(desktopFile).contains("launch claude-desktop"))
        }
    }

    @Nested
    inner class Heads {
        @Test
        fun `every AddProfiles entry is offered or excluded by name`(@TempDir home: Path) {
            val offered = mutableListOf<String>()
            val chrome = StringBuilder()
            withHome(home) {
                seedShim(home)
                runBlocking {
                    SetupCommand(
                        TestHost.host,
                        EnvReader(System::getenv),
                        prompts = SetupPrompts(
                            TestHost.err,
                            frame = WizardFrame(out = chrome, ask = ConfirmPrompt { _, d -> d }),
                            pickHeads = HeadPicker { options, _ ->
                                offered += options.map { it.value }
                                MultiSelectOutcome.Chosen(emptyList())
                            },
                        ),
                        loginHead = NO_REAL_LOGIN,
                        detect = { emptyFacts() },
                        effects = SetupEffects(
                            TestHost.host,
                            EnvReader(System::getenv),
                            add = ProfileAdd { error("empty tick must not add") },
                        ),
                    ).setup()
                }
            }
            val log = chrome.toString()
            val catalog = AddProfiles().catalog().map { it.name }.toSet()
            val named = catalog.filter { name -> "splice add $name" in log }.toSet()
            assertEquals(catalog, offered.toSet() + named, "catalog=$catalog offered=$offered named=$named log=$log")
            assertTrue("api-key" in named, log)
            assertFalse("api-key" in offered)
            assertTrue("local" in named, "a local model needs a name, URL and model before adding: $log")
            assertFalse("local" in offered, "the wizard cannot tick an incomplete local profile")
            // door-default (docs/specs/door-default.md, decision 8): the Claude plan left the tick list, since `claude`
            // runs on the door; it is named by its command instead, as a deprecated head. This replaces V4-175's
            // "claude is tickable" arm, which pinned the old behaviour.
            assertTrue("claude" in named, log)
            assertFalse("claude" in offered, log)
        }

        @Test
        fun `headless setup adds no heads and restarts zero times`(@TempDir home: Path) {
            val added = mutableListOf<String>()
            var restarts = 0
            withHome(home) {
                seedShim(home)
                runBlocking {
                    SetupCommand(
                        TestHost.host,
                        EnvReader(System::getenv),
                        loginHead = NO_REAL_LOGIN,
                        effects = SetupEffects(
                            TestHost.host,
                            EnvReader(System::getenv),
                            add = ProfileAdd { name ->
                                added += name
                                true
                            },
                            restart = DaemonRestart {
                                restarts += 1
                                true
                            },
                        ),
                    ).setup()
                }
            }
            assertEquals(emptyList<String>(), added)
            assertEquals(0, restarts)
        }

        @Test
        fun `one failing head does not abort the others`(@TempDir home: Path) {
            val added = mutableListOf<String>()
            withHome(home) {
                seedShim(home)
                val ok = runBlocking {
                    SetupCommand(
                        TestHost.host,
                        EnvReader(System::getenv),
                        prompts = SetupPrompts(
                            TestHost.err,
                            pickHeads = HeadPicker { _, _ ->
                                MultiSelectOutcome.Chosen(listOf("codex", "grok", "kimi"))
                            },
                        ),
                        loginHead = NO_REAL_LOGIN,
                        detect = { emptyFacts() },
                        effects = SetupEffects(
                            TestHost.host,
                            EnvReader(System::getenv),
                            add = ProfileAdd { name ->
                                added += name
                                name != "grok"
                            },
                            restart = DaemonRestart { true },
                        ),
                    ).setup()
                }
                assertFalse(ok, "a failed add must not report success")
            }
            assertEquals(listOf("codex", "grok", "kimi"), added)
        }

        @Test
        fun `daemon restarts at most once after adding heads`(@TempDir home: Path) {
            var restarts = 0
            withHome(home) {
                seedShim(home)
                runBlocking {
                    SetupCommand(
                        TestHost.host,
                        EnvReader(System::getenv),
                        prompts = SetupPrompts(
                            TestHost.err,
                            pickHeads = HeadPicker { _, _ -> MultiSelectOutcome.Chosen(listOf("codex", "kimi")) },
                        ),
                        loginHead = NO_REAL_LOGIN,
                        detect = { emptyFacts() },
                        effects = SetupEffects(
                            TestHost.host,
                            EnvReader(System::getenv),
                            add = ProfileAdd { true },
                            restart = DaemonRestart {
                                restarts += 1
                                true
                            },
                        ),
                    ).setup()
                }
            }
            assertEquals(1, restarts)
        }

        @Test
        fun `Summary names every ticked head`(@TempDir home: Path) {
            val chrome = StringBuilder()
            withHome(home) {
                seedShim(home)
                runBlocking {
                    SetupCommand(
                        TestHost.host,
                        EnvReader(System::getenv),
                        prompts = SetupPrompts(
                            TestHost.err,
                            frame = WizardFrame(out = chrome, ask = ConfirmPrompt { _, _ -> false }),
                            pickHeads = HeadPicker { _, _ -> MultiSelectOutcome.Chosen(listOf("muse", "deepseek")) },
                        ),
                        loginHead = NO_REAL_LOGIN,
                        effects = SetupEffects(TestHost.host, EnvReader(System::getenv)),
                        detect = { emptyFacts() },
                    ).setup()
                }
            }
            val text = chrome.toString()
            assertTrue("Plans to connect: muse, deepseek" in text, text)
        }

        @Test
        fun `a plan whose provider is in the file is shown installed and not tickable`(@TempDir home: Path) {
            val offered = mutableListOf<String>()
            val chrome = StringBuilder()
            withHome(home) {
                seedShim(home)
                seedGrok(home)
                runBlocking {
                    SetupCommand(
                        TestHost.host,
                        EnvReader(System::getenv),
                        prompts = SetupPrompts(
                            TestHost.err,
                            frame = WizardFrame(out = chrome, ask = ConfirmPrompt { _, d -> d }),
                            pickHeads = HeadPicker { options, _ ->
                                offered += options.map { it.value }
                                MultiSelectOutcome.Chosen(emptyList())
                            },
                        ),
                        loginHead = NO_REAL_LOGIN,
                        detect = { emptyFacts() },
                        effects = SetupEffects(
                            TestHost.host,
                            EnvReader(System::getenv),
                            add = ProfileAdd { error("empty tick must not add") },
                        ),
                    ).setup()
                }
            }
            assertFalse("grok" in offered, offered.toString())
            assertTrue("already installed: grok" in chrome.toString(), chrome.toString())
        }

        @Test
        fun `an upgraded file whose grok head runs on another provider shows grok installed, not offered`(
            @TempDir home: Path,
        ) {
            val offered = mutableListOf<String>()
            val chrome = StringBuilder()
            withHome(home) {
                seedShim(home)
                seedGrokHeadOnXai(home)
                runBlocking {
                    SetupCommand(
                        TestHost.host,
                        EnvReader(System::getenv),
                        prompts = SetupPrompts(
                            TestHost.err,
                            frame = WizardFrame(out = chrome, ask = ConfirmPrompt { _, d -> d }),
                            pickHeads = HeadPicker { options, _ ->
                                offered += options.map { it.value }
                                MultiSelectOutcome.Chosen(emptyList())
                            },
                        ),
                        loginHead = NO_REAL_LOGIN,
                        detect = { emptyFacts() },
                        effects = SetupEffects(
                            TestHost.host,
                            EnvReader(System::getenv),
                            add = ProfileAdd { error("empty tick must not add") },
                        ),
                    ).setup()
                }
            }
            assertFalse("grok" in offered, offered.toString())
            assertTrue("already installed: grok" in chrome.toString(), chrome.toString())
        }

        @Test
        fun `console preticks profiles whose credential is already on disk`(@TempDir home: Path) {
            var initial = emptySet<String>()
            val prompts = SetupPrompts(
                TestHost.err,
                hasConsole = { true },
                pickHeads = HeadPicker { _, selected ->
                    initial = selected
                    MultiSelectOutcome.Chosen(emptyList())
                },
            )
            withHome(home) {
                seedShim(home)
                runBlocking {
                    SetupCommand(
                        TestHost.host,
                        prompts = prompts,
                        loginHead = NO_REAL_LOGIN,
                        detect = { emptyFacts().copy(spliceOwned = setOf("chatgpt-oauth", "muse-oauth")) },
                        env = EnvReader { null },
                        effects = SetupEffects(
                            TestHost.host,
                            EnvReader(System::getenv),
                            add = ProfileAdd { error("empty tick must not add") },
                        ),
                    ).setup()
                }
            }
            assertTrue("codex" in initial, initial.toString())
            assertTrue("muse" in initial, initial.toString())
            assertFalse("grok" in initial, initial.toString())
        }

        @Test
        fun `headless pretick is empty even when credentials exist`(@TempDir home: Path) {
            var initial = setOf("sentinel")
            withHome(home) {
                seedShim(home)
                runBlocking {
                    SetupCommand(
                        TestHost.host,
                        EnvReader(System::getenv),
                        prompts = SetupPrompts(
                            TestHost.err,
                            hasConsole = { false },
                            pickHeads = HeadPicker { _, selected ->
                                initial = selected
                                MultiSelectOutcome.Chosen(emptyList())
                            },
                        ),
                        loginHead = NO_REAL_LOGIN,
                        detect = { emptyFacts().copy(spliceOwned = setOf("chatgpt-oauth")) },
                        effects = SetupEffects(
                            TestHost.host,
                            EnvReader(System::getenv),
                            add = ProfileAdd { error("empty tick must not add") },
                        ),
                    ).setup()
                }
            }
            assertEquals(emptySet<String>(), initial)
        }

        @Test
        fun `ticked api-key profiles go through the AddCommand seam`(@TempDir home: Path) {
            val added = mutableListOf<String>()
            val wanted = AddProfiles().catalog().map { it.name }.filter { it == "deepseek" || it == "openrouter" }
            withHome(home) {
                seedShim(home)
                runBlocking {
                    SetupCommand(
                        TestHost.host,
                        EnvReader(System::getenv),
                        prompts = SetupPrompts(
                            TestHost.err,
                            pickHeads = HeadPicker { _, _ -> MultiSelectOutcome.Chosen(wanted) },
                        ),
                        loginHead = NO_REAL_LOGIN,
                        detect = { emptyFacts() },
                        effects = SetupEffects(
                            TestHost.host,
                            EnvReader(System::getenv),
                            add = ProfileAdd { name ->
                                added += name
                                true
                            },
                            restart = DaemonRestart { true },
                        ),
                    ).setup()
                }
            }
            assertEquals(wanted, added)
            assertTrue("deepseek" in added, added.toString())
        }
    }

    private fun emptyFacts() = SetupFacts(
        spliceOwned = emptySet(),
        vendorCli = emptySet(),
        openRouterKey = false,
        daemonUp = false,
    )

    private fun seedShim(home: Path) {
        val share = home.resolve(".local").resolve("share").resolve("splice")
        Files.createDirectories(share)
        Files.writeString(share.resolve("splice-launch"), "#!/usr/bin/env bash\n")
    }

    private fun seedGrok(home: Path) {
        val cfg = home.resolve(".config").resolve("splice")
        Files.createDirectories(cfg)
        Files.writeString(
            cfg.resolve("splice.toml"),
            """
            [daemon]
            control_port = 3096
            [providers.grok]
            dialect = "openai-responses"
            base_url = "https://x"
            auth = { kind = "grok-oauth" }
            """.trimIndent() + "\n",
        )
    }

    /** A file an older splice wrote: the grok plan's head keyed `grok`, on a provider keyed `xai`. */
    private fun seedGrokHeadOnXai(home: Path) {
        val cfg = home.resolve(".config").resolve("splice")
        Files.createDirectories(cfg)
        Files.writeString(
            cfg.resolve("splice.toml"),
            """
            [daemon]
            control_port = 3096
            [providers.xai]
            dialect = "openai-responses"
            base_url = "https://x"
            auth = { kind = "grok-oauth" }
            [heads.grok]
            provider = "xai"
            port = 3101
            discovery_prefix = "claude-grok--"
            pinned_model = "grok-4.7"
            """.trimIndent() + "\n",
        )
    }

    /** A providers-only file with the codex plan, and [extra] after it. */
    private fun seedOauthTopology(home: Path, extra: String = "") {
        val cfg = home.resolve(".config").resolve("splice")
        Files.createDirectories(cfg)
        Files.writeString(
            cfg.resolve("splice.toml"),
            """
            [daemon]
            control_port = 3096
            [providers.codex]
            dialect = "openai-responses"
            base_url = "https://x"
            auth = { kind = "chatgpt-oauth" }
            """.trimIndent() + "\n" + extra,
        )
    }

    private fun <T> withHome(home: Path, block: () -> T): T {
        RuntimeFixture.install(home)
        return UserHome.within(home) {
            block()
        }
    }

    private fun captureStdout(block: () -> Unit): String {
        val buf = ByteArrayOutputStream()
        val prev = System.out
        System.setOut(PrintStream(buf, true))
        return try {
            block()
            buf.toString()
        } finally {
            System.setOut(prev)
        }
    }
}

/** The wizard's sign-in step. Left at its default, it runs a REAL OAuth login: on 2026-09-16 that
 *  opened accounts.x.ai in the operator's browser on every `:app:test` and then blocked in
 *  awaitCode for a callback that could never arrive, which read for a day as the daemon demanding a
 *  sign-in. Every construction here passes this instead, and LoginIo's wall now fails any test that
 *  forgets. */
private val NO_REAL_LOGIN = HeadSignIn { true }

/** An add that refuses to run: for a setup where nothing is ticked, so nothing real is added, retired or checked. */
private val NOTHING_TICKED = ProfileAdd { error("nothing is ticked") }

/** Setup's prompts with seatd declined, so a run reaches the sign-ins whether or not this machine has seatd. Read
 *  inside a stdout capture: the frame prints to System.out as it is when the prompts are made. */
private val promptsDecliningSeatd: SetupPrompts
    get() = SetupPrompts(
        TestHost.err,
        frame = WizardFrame(ask = { question, default -> question != SeatdAdvice.SEATD_INSTALL_QUESTION && default }),
        hasConsole = { true },
        spinner = Spinner(tty = false),
    )

/** A second plan that signs in, as a providers-only file holds it. */
private val GROK_PROVIDER = """
[providers.grok]
dialect = "openai-responses"
base_url = "https://x"
auth = { kind = "grok-oauth" }
""".trimIndent() + "\n"

/** An env var no machine sets, so the close's readiness check cannot find a key for it. */
private const val CLOSE_KEY = "TEST_SETUP_CLOSE_KEY"

private val HEADLESS_ORACLE = """
[daemon]
control_port = 3096
# Reasoning display (edit + restart; env/PATCH still override):
show_reasoning = "text"
summary = "detailed"
replay_reasoning = true
mcp_share = true

[defaults]
# How far back splice keeps this install's history: the hourly spend totals and the request
# records, as one window. Days, or "forever". Change it here, or on Settings > Your data in the
# console, where shortening it says how many turns it would delete and deletes nothing until you
# say yes. An install made before this line existed keeps the 90 days it already had.
historyRetentionDays = "35"

# No provider is connected on first run. Connect a plan with `splice setup`, or add a
# specific profile with `splice add <profile>`. The ChatGPT, Grok, Kimi and Muse sign-in examples
# are in splice.example.toml.
""".trimIndent() + "\n"
