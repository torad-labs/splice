package splice.app.modes;

import java.io.IOException;
import java.nio.file.Path;
import java.nio.file.SecureDirectoryStream;
import java.nio.file.attribute.BasicFileAttributeView;

/** Ask the JDK for the identity of the open handle, not another lookup of its pathname. */
final class ProjectDirectory {
    private ProjectDirectory() {}

    static String identity(SecureDirectoryStream<Path> directory) throws IOException {
        return directory.getFileAttributeView(BasicFileAttributeView.class).readAttributes().fileKey().toString();
    }
}
