// Console pages are loaded by Chromium. These JVM suites also read classpath assets or
// serve them through ControlServer. Keep Gradle's ordinary :app:test setup and its filters.
export const CONSOLE_BROWSER = ":consoleTests";
export const CONSOLE_JVM = [
  ":app:test",
  "--tests=splice.app.console.SettingsCoverageTest",
  "--tests=splice.app.control.ConsoleMovedPagesTest",
  "--tests=splice.app.control.ControlServerAccessTest",
  "--tests=splice.app.control.ControlServerTest",
];

export function onlyConsoleAssets(paths: readonly string[]): boolean {
  return paths.length > 0 && paths.every((path) => path.startsWith("app/src/main/resources/console/"));
}

// Match the actual command, not a label or a filename. An extra task, an unfiltered
// :app:test, a native target or a packaging option still needs the matching platform.
export function portableConsoleRun(args: readonly string[]): boolean {
  const tasks = args.filter((arg) => !["--parallel", "--build-cache", "--continue", "--profile"].includes(arg));
  if (tasks.length === 1 && tasks[0] === CONSOLE_BROWSER) return true;
  return tasks.join("\n") === [...CONSOLE_JVM, "lawSuites", CONSOLE_BROWSER].join("\n");
}

export function hasConsoleJvm(args: readonly string[]): boolean {
  const at = args.indexOf(CONSOLE_JVM[0]!);
  return at >= 0 && CONSOLE_JVM.every((arg, index) => arg === args[at + index]);
}
