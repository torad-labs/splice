package purge;

import java.io.*;
import java.nio.file.*;
import java.util.zip.GZIPOutputStream;
import org.jacoco.agent.rt.IAgent;
import org.jacoco.agent.rt.RT;
import org.junit.platform.engine.TestExecutionResult;
import org.junit.platform.engine.support.descriptor.MethodSource;
import org.junit.platform.launcher.*;

/** Writes the product code each single test ran: one record per test, one file per test JVM. */
public class PerTest implements TestExecutionListener {
    private final IAgent agent = RT.getAgent();
    private DataOutputStream out;

    private DataOutputStream out() throws IOException {
        if (out == null) {
            Path dir = Path.of(System.getenv("PURGE_COVER_DIR"));
            Files.createDirectories(dir);
            out = new DataOutputStream(new BufferedOutputStream(new GZIPOutputStream(new FileOutputStream(dir.resolve(ProcessHandle.current().pid() + "-" + System.nanoTime() + ".gz").toFile()), 1 << 16)));
        }
        return out;
    }

    @Override public void executionStarted(TestIdentifier id) { if (id.isTest()) agent.reset(); }

    @Override public synchronized void executionFinished(TestIdentifier id, TestExecutionResult result) {
        if (!id.isTest()) return;
        try {
            byte[] data = agent.getExecutionData(true);
            String name = id.getSource().filter(MethodSource.class::isInstance).map(MethodSource.class::cast)
                .map(m -> m.getClassName() + "\t" + m.getMethodName()).orElse("?\t" + id.getDisplayName());
            DataOutputStream o = out();
            o.writeUTF(name + "\t" + result.getStatus());
            o.writeInt(data.length);
            o.write(data);
        } catch (IOException e) { throw new UncheckedIOException(e); }
    }

    @Override public void testPlanExecutionFinished(TestPlan plan) {
        try { if (out != null) { out.close(); out = null; } } catch (IOException e) { throw new UncheckedIOException(e); }
    }
}
