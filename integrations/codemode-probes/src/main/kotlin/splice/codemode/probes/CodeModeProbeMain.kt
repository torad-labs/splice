package splice.codemode.probes

/**
 * Process entry for the candidate-bound Code Mode probe runner. It lives in the probe jar, outside the
 * production candidate, so a parity run proves production classes came from the candidate and probe classes
 * came from this runner.
 */
public suspend fun main(args: Array<String>) {
    CodeModeParityProbe.run(args)
}
