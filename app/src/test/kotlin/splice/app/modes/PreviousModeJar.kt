package splice.app.modes

import java.io.ByteArrayOutputStream
import java.nio.file.Files
import java.nio.file.Path
import java.util.jar.JarOutputStream
import javax.tools.ToolProvider

/** Compile against only the JVM signatures used from b9e1927f67^, never the test runtime's Splice.
 *  Only the consumer goes in the archive: every symbolic reference must resolve on today's daemon. */
internal fun previousModeJar(root: Path): ByteArray {
    val classes = Files.createDirectory(root.resolve("classes"))
    val sources = (previousApi + ("Previous" to CONSUMER)).map { (name, source) ->
        Files.writeString(root.resolve("$name.java"), source).toString()
    }
    val diagnostics = ByteArrayOutputStream()
    val compiler = requireNotNull(ToolProvider.getSystemJavaCompiler()) { "The compatibility test requires a JDK" }
    val exit = compiler.run(
        null,
        null,
        diagnostics,
        "-proc:none",
        "-classpath",
        classes.toString(),
        "-d",
        classes.toString(),
        *sources.toTypedArray(),
    )
    check(exit == 0) { diagnostics.toString(Charsets.UTF_8) }
    val bytes = ByteArrayOutputStream()
    JarOutputStream(bytes).use { jar ->
        jar.put("legacy/Previous.class", Files.readAllBytes(classes.resolve("legacy/Previous.class")))
        jar.put("META-INF/services/splice.modes.api.Mode", "legacy.Previous\n".toByteArray())
        jar.put("splice-modes/index", "previous\npreviousmcp\n".toByteArray())
        jar.mode("previous", "door")
        jar.mode("previousmcp", "mcp")
    }
    return bytes.toByteArray()
}

private fun JarOutputStream.mode(name: String, kind: String) {
    val folder = "splice-modes/$name"
    put(
        "$folder/mode.toml",
        """
        name = "$name"
        summary = "Previous API consumer"
        server = "$name"
        handler = "legacy.Previous"
        kind = "$kind"
        tools = ["who", "strict", "reject"]
        """.trimIndent().toByteArray(),
    )
    for (tool in listOf("who", "strict", "reject")) {
        put("$folder/tools/$tool.json", """{"type":"object"}""".toByteArray())
        put("$folder/tools/$tool.md", "Calls $tool.".toByteArray())
    }
}

private const val API = "package splice.modes.api;"
private const val SERVER = "package splice.core.server;"

private val previousApi = mapOf(
    "Mode" to """
        $API
        import splice.core.server.*;
        public interface Mode {
            ModeAnswer answer(ModeCall call);
            default ModResponse serve(ModRequest request) { return null; }
        }
    """,
    "ModeCall" to """
        $API
        public class ModeCall {
            public native String getTool();
            public native ModeSession getSession();
            public native kotlinx.serialization.json.JsonObject getInput();
        }
    """,
    "JsonObject" to "package kotlinx.serialization.json; public class JsonObject {}",
    "ModeSession" to """
        $API
        public class ModeSession {
            public native String getId();
            public native ModeCaller getCaller();
        }
    """,
    "ModeCaller" to "$API public enum ModeCaller { DOOR, HEAD, DESKTOP; public native String getWire(); }",
    "ModeAnswer" to """
        $API
        public abstract class ModeAnswer {
            public static final class Text extends ModeAnswer { public Text(String text) {} }
            public static final class Error extends ModeAnswer { public Error(String text) {} }
        }
    """,
    "ModRequest" to """
        $SERVER
        public class ModRequest {
            public native String text();
            public native ModCaller getCaller();
        }
    """,
    "ModCaller" to "$SERVER public class ModCaller { public native String getPerson(); }",
    "ModResponse" to """
        $SERVER
        public class ModResponse { public ModResponse(int code, String type, byte[] body) {} }
    """,
)

private const val CONSUMER = """
    package legacy;
    import splice.modes.api.*;
    import splice.core.server.*;
    import java.nio.charset.StandardCharsets;

    public final class Previous implements Mode {
        @Override public ModeAnswer answer(ModeCall call) {
            ModeSession session = call.getSession();
            ModeCaller caller = session.getCaller();
            // Legal under the old non-null contract, unlike the defensive "who" tool.
            if (call.getTool().equals("strict")) return new ModeAnswer.Text(caller.getWire());
            if (call.getTool().equals("reject")) return new ModeAnswer.Error("declined");
            String who = caller == null ? "unknown" : caller.getWire();
            return new ModeAnswer.Text(who + ":" + session.getId() + ":" + call.getInput());
        }

        @Override public ModResponse serve(ModRequest request) {
            if (!request.text().equals("hello")) throw new IllegalStateException(request.text());
            String result = request.getCaller().getPerson() + ":" + request.text();
            return new ModResponse(200, "text/plain", result.getBytes(StandardCharsets.UTF_8));
        }
    }
"""
