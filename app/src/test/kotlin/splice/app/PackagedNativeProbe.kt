// Child JVM for PackagedCodeModeTest: the only project classpath is the shipped fat JAR, so the native host resource
// and the runtime that opens it are the ones the jar carries.
package splice.app

import kotlinx.coroutines.runBlocking
import splice.codemode.NativeCodeModeRuntime
import splice.upstream.codemode.CodeModeStep

internal object PackagedNativeProbe {
    @JvmStatic
    fun main(args: Array<String>) {
        val output = runBlocking {
            NativeCodeModeRuntime().use { runtime ->
                val step = runtime.startSession("packaged", "text(6 * 7);", emptySet()).advance()
                (step as CodeModeStep.Completed).output
            }
        }
        println(output)
    }
}
