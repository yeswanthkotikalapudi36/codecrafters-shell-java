import java.io.File;
import java.io.IOException;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.nio.file.StandardOpenOption;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.TimeUnit;

public class Main {

    private static Path currentDirectory =
            Paths.get("").toAbsolutePath().normalize();

    private static final List<Job> jobs = new ArrayList<>();

    private static final String[] BUILTINS = {
        "echo", "exit", "type", "pwd", "cd", "jobs"
    };

    private static class Job {
        private final int jobNumber;
        private final Process process;
        private final String command;

        Job(int jobNumber, Process process, String command) {
            this.jobNumber = jobNumber;
            this.process = process;
            this.command = command;
        }
    }

    // ------------------------------------------------------------------ //
    //  Terminal raw-mode helpers                                           //
    // ------------------------------------------------------------------ //

    private static void enableRawMode() {
        try {
            new ProcessBuilder("stty", "-icanon", "-echo", "min", "1")
                    .inheritIO()
                    .start()
                    .waitFor();
        } catch (Exception ignored) {}
    }

    private static void restoreTerminal() {
        try {
            new ProcessBuilder("stty", "icanon", "echo")
                    .inheritIO()
                    .start()
                    .waitFor();
        } catch (Exception ignored) {}
    }

    // ------------------------------------------------------------------ //
    //  main                                                                //
    // ------------------------------------------------------------------ //

    public static void main(String[] args) throws Exception {
        enableRawMode();
        Runtime.getRuntime().addShutdownHook(
                new Thread(Main::restoreTerminal));

        while (true) {
            reapCompletedJobsBeforePrompt();

            System.out.print("$ ");
            System.out.flush();

            String input = readLineWithTabCompletion();

            if (input == null) {
                break;
            }

            String originalCommand = input.trim();
            List<String> commandParts = parseCommandLine(input);

            if (commandParts.isEmpty()) {
                continue;
            }

            String stdoutFile  = null;
            String stderrFile  = null;
            boolean appendStdout = false;
            boolean appendStderr = false;

            List<String> actualCommandParts = new ArrayList<>();

            for (int i = 0; i < commandParts.size(); i++) {
                String token = commandParts.get(i);

                if ((token.equals(">") || token.equals("1>")) && i + 1 < commandParts.size()) {
                    stdoutFile   = commandParts.get(++i);
                    appendStdout = false;
                } else if ((token.equals(">>") || token.equals("1>>")) && i + 1 < commandParts.size()) {
                    stdoutFile   = commandParts.get(++i);
                    appendStdout = true;
                } else if (token.equals("2>") && i + 1 < commandParts.size()) {
                    stderrFile   = commandParts.get(++i);
                    appendStderr = false;
                } else if (token.equals("2>>") && i + 1 < commandParts.size()) {
                    stderrFile   = commandParts.get(++i);
                    appendStderr = true;
                } else {
                    actualCommandParts.add(token);
                }
            }

            commandParts = actualCommandParts;

            boolean runInBackground = false;
            if (!commandParts.isEmpty()
                    && commandParts.get(commandParts.size() - 1).equals("&")) {
                runInBackground = true;
                commandParts.remove(commandParts.size() - 1);
            }

            if (commandParts.isEmpty()) continue;

            if (commandParts.contains("|")) {
                runPipeline(commandParts, stdoutFile, appendStdout, stderrFile, appendStderr);
                continue;
            }

            String command = commandParts.get(0);

            if (isBuiltin(command) && stderrFile != null) {
                if (appendStderr) ensureFileExists(stderrFile);
                else              truncateFile(stderrFile);
            }

            if (command.equals("exit")) {
                break;
            } else if (command.equals("echo")) {
                handleEcho(commandParts, stdoutFile, appendStdout);
            } else if (command.equals("pwd")) {
                writeOutput(currentDirectory.toString(), stdoutFile, appendStdout);
            } else if (command.equals("cd")) {
                if (commandParts.size() >= 2)
                    changeDirectory(commandParts.get(1), stderrFile, appendStderr);
            } else if (command.equals("type")) {
                if (commandParts.size() >= 2)
                    writeOutput(getTypeResult(commandParts.get(1)), stdoutFile, appendStdout);
            } else if (command.equals("jobs")) {
                handleJobs(stdoutFile, appendStdout);
            } else {
                runExternalCommand(commandParts, stdoutFile, appendStdout,
                        stderrFile, appendStderr, runInBackground, originalCommand);
            }
        }
    }

    // ------------------------------------------------------------------ //
    //  Line editor with TAB completion                                     //
    // ------------------------------------------------------------------ //

    private static String readLineWithTabCompletion() throws IOException {
        StringBuilder line = new StringBuilder();

        while (true) {
            int b = System.in.read();

            if (b == -1) {
                return line.length() == 0 ? null : line.toString();
            }

            if (b == '\n' || b == '\r') {
                System.out.print("\r\n");
                System.out.flush();
                return line.toString();
            }

            if (b == '\t') {
                String completed = attemptCompletion(line.toString());
                if (completed != null) {
                    // Rewrite the prompt line with the completed text
                    clearLine(line.length());
                    System.out.print(completed);
                    System.out.flush();
                    line.setLength(0);
                    line.append(completed);
                }
                // Multiple or zero matches → ignore TAB (no bell)
                continue;
            }

            // Backspace: DEL (127) or BS (8)
            if (b == 127 || b == 8) {
                if (line.length() > 0) {
                    line.deleteCharAt(line.length() - 1);
                    System.out.print("\b \b");
                    System.out.flush();
                }
                continue;
            }

            // Ctrl-C
            if (b == 3) {
                System.out.print("^C\r\n");
                System.out.flush();
                line.setLength(0);
                return "";
            }

            // Ctrl-D on non-empty line: ignore; on empty line: EOF
            if (b == 4) {
                return line.length() == 0 ? null : line.toString();
            }

            line.append((char) b);
            System.out.print((char) b);
            System.out.flush();
        }
    }

    /** Erase `len` characters to the left of the cursor (without touching the "$ " prompt). */
    private static void clearLine(int len) {
        for (int i = 0; i < len; i++) System.out.print("\b");
        for (int i = 0; i < len; i++) System.out.print(" ");
        for (int i = 0; i < len; i++) System.out.print("\b");
        System.out.flush();
    }

    /**
     * Returns the completed string (no trailing newline, includes trailing space)
     * when exactly one match exists, otherwise null.
     */
    private static String attemptCompletion(String currentLine) {
        // Only complete the command name (first token — no space typed yet)
        if (currentLine.contains(" ")) return null;

        String prefix = currentLine;
        if (prefix.isEmpty()) return null;

        List<String> matches = new ArrayList<>();

        // Builtins
        for (String builtin : BUILTINS) {
            if (builtin.startsWith(prefix)) matches.add(builtin);
        }

        // Executables on PATH
        String pathEnv = System.getenv("PATH");
        if (pathEnv != null && !pathEnv.isEmpty()) {
            for (String dir : pathEnv.split(File.pathSeparator)) {
                File d = new File(dir);
                if (!d.isDirectory()) continue;
                File[] files = d.listFiles();
                if (files == null) continue;
                for (File f : files) {
                    if (f.getName().startsWith(prefix) && f.canExecute()
                            && !matches.contains(f.getName())) {
                        matches.add(f.getName());
                    }
                }
            }
        }

        return matches.size() == 1 ? matches.get(0) + " " : null;
    }

    // ------------------------------------------------------------------ //
    //  Pipeline helpers                                                    //
    // ------------------------------------------------------------------ //

    private static void runPipeline(
            List<String> tokens,
            String stdoutFile, boolean appendStdout,
            String stderrFile, boolean appendStderr
    ) throws Exception {

        List<List<String>> stages = splitPipeline(tokens);
        if (stages == null || stages.size() < 2) return;

        int lastBuiltinIndex = -1;
        for (int i = 0; i < stages.size(); i++) {
            if (!stages.get(i).isEmpty() && isBuiltin(stages.get(i).get(0)))
                lastBuiltinIndex = i;
        }

        if (lastBuiltinIndex == -1) {
            runExternalPipeline(stages, stdoutFile, appendStdout, stderrFile, appendStderr);
            return;
        }

        String builtinOutput = executeBuiltinForPipeline(
                stages.get(lastBuiltinIndex), stderrFile, appendStderr);

        if (lastBuiltinIndex == stages.size() - 1) {
            writeExactOutput(builtinOutput, stdoutFile, appendStdout);
            return;
        }

        List<List<String>> remaining = new ArrayList<>();
        for (int i = lastBuiltinIndex + 1; i < stages.size(); i++)
            remaining.add(stages.get(i));

        runExternalPipelineWithInput(remaining,
                builtinOutput.getBytes(StandardCharsets.UTF_8),
                stdoutFile, appendStdout, stderrFile, appendStderr);
    }

    private static List<List<String>> splitPipeline(List<String> tokens) {
        List<List<String>> stages = new ArrayList<>();
        List<String> cur = new ArrayList<>();
        for (String t : tokens) {
            if (t.equals("|")) {
                if (cur.isEmpty()) return null;
                stages.add(cur); cur = new ArrayList<>();
            } else { cur.add(t); }
        }
        if (cur.isEmpty()) return null;
        stages.add(cur);
        return stages;
    }

    private static void runExternalPipeline(
            List<List<String>> stages,
            String stdoutFile, boolean appendStdout,
            String stderrFile, boolean appendStderr
    ) throws Exception {
        List<ProcessBuilder> builders = new ArrayList<>();
        for (List<String> stage : stages) {
            if (stage.isEmpty()) return;
            if (findExecutable(stage.get(0)) == null) {
                writeError(stage.get(0) + ": command not found", stderrFile, appendStderr);
                return;
            }
            ProcessBuilder pb = new ProcessBuilder(stage);
            pb.directory(currentDirectory.toFile());
            pb.redirectError(ProcessBuilder.Redirect.INHERIT);
            builders.add(pb);
        }
        builders.get(0).redirectInput(ProcessBuilder.Redirect.INHERIT);
        configureFinalPipelineOutput(builders.get(builders.size()-1),
                stdoutFile, appendStdout, stderrFile, appendStderr);
        List<Process> procs = ProcessBuilder.startPipeline(builders);
        procs.get(procs.size()-1).waitFor();
        for (int i = 0; i < procs.size()-1; i++) stopProcess(procs.get(i));
    }

    private static void runExternalPipelineWithInput(
            List<List<String>> stages, byte[] input,
            String stdoutFile, boolean appendStdout,
            String stderrFile, boolean appendStderr
    ) throws Exception {
        if (stages.isEmpty()) {
            writeExactOutput(new String(input, StandardCharsets.UTF_8), stdoutFile, appendStdout);
            return;
        }
        List<ProcessBuilder> builders = new ArrayList<>();
        for (List<String> stage : stages) {
            if (stage.isEmpty()) return;
            if (findExecutable(stage.get(0)) == null) {
                writeError(stage.get(0) + ": command not found", stderrFile, appendStderr);
                return;
            }
            ProcessBuilder pb = new ProcessBuilder(stage);
            pb.directory(currentDirectory.toFile());
            pb.redirectError(ProcessBuilder.Redirect.INHERIT);
            builders.add(pb);
        }
        configureFinalPipelineOutput(builders.get(builders.size()-1),
                stdoutFile, appendStdout, stderrFile, appendStderr);
        if (builders.size() == 1) {
            Process p = builders.get(0).start();
            writeToProcessInput(p, input);
            p.waitFor();
            return;
        }
        List<Process> procs = ProcessBuilder.startPipeline(builders);
        writeToProcessInput(procs.get(0), input);
        procs.get(procs.size()-1).waitFor();
        for (int i = 0; i < procs.size()-1; i++) stopProcess(procs.get(i));
    }

    private static void configureFinalPipelineOutput(
            ProcessBuilder pb,
            String stdoutFile, boolean appendStdout,
            String stderrFile, boolean appendStderr) {
        if (stdoutFile == null) pb.redirectOutput(ProcessBuilder.Redirect.INHERIT);
        else {
            File f = resolvePath(stdoutFile).toFile();
            pb.redirectOutput(appendStdout ? ProcessBuilder.Redirect.appendTo(f)
                                           : ProcessBuilder.Redirect.to(f));
        }
        if (stderrFile == null) pb.redirectError(ProcessBuilder.Redirect.INHERIT);
        else {
            File f = resolvePath(stderrFile).toFile();
            pb.redirectError(appendStderr ? ProcessBuilder.Redirect.appendTo(f)
                                          : ProcessBuilder.Redirect.to(f));
        }
    }

    private static void writeToProcessInput(Process p, byte[] input) {
        try (OutputStream os = p.getOutputStream()) {
            os.write(input); os.flush();
        } catch (IOException ignored) {}
    }

    private static String executeBuiltinForPipeline(
            List<String> parts, String stderrFile, boolean appendStderr
    ) throws IOException {
        if (parts.isEmpty()) return "";
        String cmd = parts.get(0);
        String nl  = System.lineSeparator();
        switch (cmd) {
            case "echo": return (parts.size() > 1
                    ? String.join(" ", parts.subList(1, parts.size())) : "") + nl;
            case "pwd":  return currentDirectory + nl;
            case "type": return parts.size() < 2 ? "" : getTypeResult(parts.get(1)) + nl;
            case "jobs": { String o = buildJobsOutput(); return o.isEmpty() ? "" : o + nl; }
            case "cd":
                if (parts.size() >= 2) changeDirectory(parts.get(1), stderrFile, appendStderr);
                return "";
        }
        return "";
    }

    // ------------------------------------------------------------------ //
    //  Command parsing                                                     //
    // ------------------------------------------------------------------ //

    private static List<String> parseCommandLine(String input) {
        List<String> args = new ArrayList<>();
        StringBuilder cur  = new StringBuilder();
        boolean inSingle = false, inDouble = false, started = false;

        for (int i = 0; i < input.length(); i++) {
            char ch = input.charAt(i);

            if (inSingle) {
                if (ch == '\'') inSingle = false;
                else cur.append(ch);
                started = true; continue;
            }
            if (inDouble) {
                if (ch == '"') { inDouble = false; started = true; }
                else if (ch == '\\' && i+1 < input.length()) {
                    char nx = input.charAt(i+1);
                    if (nx == '"' || nx == '\\') { cur.append(nx); i++; }
                    else cur.append('\\');
                    started = true;
                } else { cur.append(ch); started = true; }
                continue;
            }
            if      (ch == '\'') { inSingle = true;  started = true; }
            else if (ch == '"')  { inDouble = true;  started = true; }
            else if (ch == '\\' && i+1 < input.length()) {
                cur.append(input.charAt(++i)); started = true;
            } else if (Character.isWhitespace(ch)) {
                if (started) { args.add(cur.toString()); cur.setLength(0); started = false; }
            } else { cur.append(ch); started = true; }
        }
        if (started) args.add(cur.toString());
        return args;
    }

    // ------------------------------------------------------------------ //
    //  Builtin handlers                                                    //
    // ------------------------------------------------------------------ //

    private static void handleEcho(List<String> parts, String out, boolean app) throws IOException {
        String text = parts.size() > 1 ? String.join(" ", parts.subList(1, parts.size())) : "";
        writeOutput(text, out, app);
    }

    private static void handleJobs(String out, boolean app) throws IOException {
        String output = buildJobsOutput();
        if (output.isEmpty()) {
            if (out != null) { if (app) ensureFileExists(out); else truncateFile(out); }
            return;
        }
        writeOutput(output, out, app);
    }

    private static String buildJobsOutput() {
        if (jobs.isEmpty()) return "";
        Job cur  = jobs.get(jobs.size()-1);
        Job prev = jobs.size() >= 2 ? jobs.get(jobs.size()-2) : null;

        List<Job> sorted = new ArrayList<>(jobs);
        sorted.sort((a,b) -> Integer.compare(a.jobNumber, b.jobNumber));

        StringBuilder sb = new StringBuilder();
        List<Job> done   = new ArrayList<>();

        for (int i = 0; i < sorted.size(); i++) {
            Job j = sorted.get(i);
            String marker = getJobMarker(j, cur, prev);
            boolean finished = hasProcessFinished(j.process);
            String status, displayCmd;
            if (finished) {
                status = "Done"; displayCmd = removeTrailingAmpersand(j.command);
                reapProcess(j.process); done.add(j);
            } else { status = "Running"; displayCmd = j.command; }
            sb.append(String.format("[%d]%s  %-24s%s", j.jobNumber, marker, status, displayCmd));
            if (i < sorted.size()-1) sb.append(System.lineSeparator());
        }
        jobs.removeAll(done);
        return sb.toString();
    }

    private static void reapCompletedJobsBeforePrompt() {
        if (jobs.isEmpty()) return;
        Job cur  = jobs.get(jobs.size()-1);
        Job prev = jobs.size() >= 2 ? jobs.get(jobs.size()-2) : null;

        List<Job> sorted = new ArrayList<>(jobs);
        sorted.sort((a,b) -> Integer.compare(a.jobNumber, b.jobNumber));
        List<Job> done = new ArrayList<>();

        for (Job j : sorted) {
            if (hasProcessFinished(j.process)) {
                reapProcess(j.process);
                System.out.printf("[%d]%s  %-24s%s%n",
                        j.jobNumber, getJobMarker(j,cur,prev),
                        "Done", removeTrailingAmpersand(j.command));
                done.add(j);
            }
        }
        jobs.removeAll(done);
    }

    private static boolean hasProcessFinished(Process p) {
        if (!p.isAlive()) return true;
        try { return p.waitFor(100, TimeUnit.MILLISECONDS); }
        catch (InterruptedException e) { Thread.currentThread().interrupt(); return false; }
    }

    private static String getJobMarker(Job j, Job cur, Job prev) {
        if (j == cur)  return "+";
        if (j == prev) return "-";
        return " ";
    }

    private static int getSmallestAvailableJobNumber() {
        int n = 1;
        outer: while (true) {
            for (Job j : jobs) if (j.jobNumber == n) { n++; continue outer; }
            return n;
        }
    }

    private static void reapProcess(Process p) {
        try { p.waitFor(); } catch (InterruptedException e) { Thread.currentThread().interrupt(); }
    }

    private static void stopProcess(Process p) {
        if (!p.isAlive()) { reapProcess(p); return; }
        p.destroy();
        try {
            if (!p.waitFor(100, TimeUnit.MILLISECONDS)) { p.destroyForcibly(); p.waitFor(); }
        } catch (InterruptedException e) { Thread.currentThread().interrupt(); }
    }

    private static String removeTrailingAmpersand(String cmd) {
        return cmd.replaceFirst("\\s*&\\s*$", "");
    }

    // ------------------------------------------------------------------ //
    //  cd / type / isBuiltin / findExecutable                             //
    // ------------------------------------------------------------------ //

    private static void changeDirectory(String dir, String errFile, boolean app) throws IOException {
        Path nd;
        if (dir.equals("~")) {
            String home = System.getenv("HOME");
            if (home == null || home.isEmpty()) {
                writeError("cd: ~: No such file or directory", errFile, app); return;
            }
            nd = Paths.get(home);
        } else {
            Path rp = Paths.get(dir);
            nd = rp.isAbsolute() ? rp : currentDirectory.resolve(rp);
        }
        nd = nd.toAbsolutePath().normalize();
        if (Files.isDirectory(nd)) currentDirectory = nd;
        else writeError("cd: " + dir + ": No such file or directory", errFile, app);
    }

    private static String getTypeResult(String cmd) {
        if (isBuiltin(cmd)) return cmd + " is a shell builtin";
        String p = findExecutable(cmd);
        return p != null ? cmd + " is " + p : cmd + ": not found";
    }

    private static boolean isBuiltin(String cmd) {
        return cmd.equals("echo") || cmd.equals("exit") || cmd.equals("type")
            || cmd.equals("pwd")  || cmd.equals("cd")   || cmd.equals("jobs");
    }

    private static String findExecutable(String cmd) {
        String path = System.getenv("PATH");
        if (path == null || path.isEmpty()) return null;
        for (String dir : path.split(File.pathSeparator)) {
            File f = new File(dir, cmd);
            if (f.isFile() && f.canExecute()) return f.getPath();
        }
        return null;
    }

    // ------------------------------------------------------------------ //
    //  I/O helpers                                                         //
    // ------------------------------------------------------------------ //

    private static Path resolvePath(String name) {
        Path p = Paths.get(name);
        return p.isAbsolute() ? p.normalize() : currentDirectory.resolve(p).normalize();
    }

    private static void truncateFile(String name) throws IOException {
        Files.writeString(resolvePath(name), "", StandardCharsets.UTF_8,
                StandardOpenOption.CREATE, StandardOpenOption.TRUNCATE_EXISTING, StandardOpenOption.WRITE);
    }

    private static void ensureFileExists(String name) throws IOException {
        Path p = resolvePath(name);
        if (!Files.exists(p)) Files.createFile(p);
    }

    private static void writeOutput(String text, String outFile, boolean append) throws IOException {
        writeExactOutput(text + System.lineSeparator(), outFile, append);
    }

    private static void writeExactOutput(String text, String outFile, boolean append) throws IOException {
        if (outFile == null) { System.out.print(text); System.out.flush(); return; }
        Path p = resolvePath(outFile);
        Files.writeString(p, text, StandardCharsets.UTF_8,
                StandardOpenOption.CREATE,
                append ? StandardOpenOption.APPEND : StandardOpenOption.TRUNCATE_EXISTING,
                StandardOpenOption.WRITE);
    }

    private static void writeError(String text, String errFile, boolean append) throws IOException {
        if (errFile == null) { System.err.println(text); return; }
        Files.writeString(resolvePath(errFile), text + System.lineSeparator(), StandardCharsets.UTF_8,
                StandardOpenOption.CREATE,
                append ? StandardOpenOption.APPEND : StandardOpenOption.TRUNCATE_EXISTING,
                StandardOpenOption.WRITE);
    }

    // ------------------------------------------------------------------ //
    //  External command                                                    //
    // ------------------------------------------------------------------ //

    private static void runExternalCommand(
            List<String> parts,
            String stdoutFile, boolean appendStdout,
            String stderrFile, boolean appendStderr,
            boolean bg, String originalCmd
    ) throws Exception {
        String prog = parts.get(0);
        if (findExecutable(prog) == null) {
            writeError(prog + ": command not found", stderrFile, appendStderr); return;
        }
        ProcessBuilder pb = new ProcessBuilder(parts);
        pb.directory(currentDirectory.toFile());
        pb.redirectInput(ProcessBuilder.Redirect.INHERIT);

        if (stdoutFile == null) pb.redirectOutput(ProcessBuilder.Redirect.INHERIT);
        else {
            File f = resolvePath(stdoutFile).toFile();
            pb.redirectOutput(appendStdout ? ProcessBuilder.Redirect.appendTo(f)
                                           : ProcessBuilder.Redirect.to(f));
        }
        if (stderrFile == null) pb.redirectError(ProcessBuilder.Redirect.INHERIT);
        else {
            File f = resolvePath(stderrFile).toFile();
            pb.redirectError(appendStderr ? ProcessBuilder.Redirect.appendTo(f)
                                          : ProcessBuilder.Redirect.to(f));
        }

        Process p = pb.start();
        if (bg) {
            int n = getSmallestAvailableJobNumber();
            jobs.add(new Job(n, p, originalCmd));
            System.out.println("[" + n + "] " + p.pid());
        } else {
            p.waitFor();
        }
    }
}
