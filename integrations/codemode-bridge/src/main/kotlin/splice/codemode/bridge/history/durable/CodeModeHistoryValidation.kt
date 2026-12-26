package splice.codemode.bridge.history.durable

import kotlinx.serialization.SerializationException
import splice.codemode.bridge.CodeModePersistenceException
import splice.codemode.bridge.CodeModeStorageException
import splice.codemode.bridge.CodeModeStorageOperation
import splice.codemode.bridge.CodeModeStorageProblem
import splice.core.memory.HeapCapacityException
import java.io.IOException

/** History boundary failures retain their persistence category and source cause. */
internal object CodeModeHistoryValidation {
    fun legacy(state: CodeModeHistoryState, key: String) {
        require(state.key == key && state.version == 1) { "Legacy authoritative history identity is invalid" }
    }

    inline fun <T> guarded(kind: CodeModeStorageOperation, operation: () -> T): T = try {
        operation()
    } catch (error: CodeModePersistenceException) {
        throw error
    } catch (error: HeapCapacityException) {
        // Capacity refusal leaves the committed revision intact and is retryable when the reservation is available.
        throw error
    } catch (error: SerializationException) {
        throw CodeModePersistenceException(
            CodeModeStorageException.Invalid(CodeModeStorageProblem.DECODE, error),
            false,
            kind,
        )
    } catch (error: IllegalArgumentException) {
        throw CodeModePersistenceException(
            CodeModeStorageException.Invalid(CodeModeStorageProblem.INVALID_REVISION, error),
            false,
            kind,
        )
    } catch (error: IOException) {
        throw CodeModePersistenceException(error, false, kind)
    }
}
