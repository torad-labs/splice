// Both the JVM shards and the disposable mode builds compile the app on hosted runners.
export const hostedCompiler = "-Pkotlin.daemon.jvmargs=-Xmx3072m -XX:MaxMetaspaceSize=512m -XX:+UseG1GC";
