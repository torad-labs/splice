package splice.diagnostics.doctor

import java.nio.file.Path

private val PLAIN = Regex("[A-Za-z0-9_./@%+:=,-]+")

/** [path] as one word of a line a person pastes into a shell: as it is when no shell reads anything into it, else in
 *  single quotes. It is absolute, so no name can pass for an option. */
internal class ShellPath(path: Path) {
    private val text = path.toAbsolutePath().toString()

    override fun toString(): String = if (PLAIN.matches(text)) text else "'${text.replace("'", "'\\''")}'"
}
