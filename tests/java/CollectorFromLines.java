import lia.Monitor.monitor.DataReceiver;
import lia.Monitor.monitor.Result;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;

/**
 * The collector with lines on its standard input where MonALISA would be. A line is one result: the time in milliseconds,
 * the node, then name=value, separated by tabs. The line `null` is no result at all. What MonalisaSource would do about a
 * silence is only said here: the test decides what comes afterwards.
 */
public final class CollectorFromLines implements Source {
    @Override
    public void start(DataReceiver receiver) {
        Thread lines = new Thread(() -> {
            try (BufferedReader in = new BufferedReader(new InputStreamReader(System.in, StandardCharsets.UTF_8))) {
                for (String line; (line = in.readLine()) != null;) receiver.addResult(line.equals("null") ? null : result(line));
            } catch (IOException e) {
                throw new IllegalStateException(e);
            } catch (Exception e) {
                throw new IllegalStateException("the receiver must not throw", e);
            }
        }, "lines");
        lines.setDaemon(true);
        lines.start();
    }

    @Override
    public void otherProxy() {
        Log.line("the test source is asked for another proxy");
    }

    private static Result result(String line) {
        String[] parts = line.split("\t", -1);
        Result r = new Result();
        r.time = Long.parseLong(parts[0]);
        r.NodeName = parts[1];
        r.FarmName = "CERN";
        r.ClusterName = "TaskQueue_Jobs_ALICE";
        r.param_name = new String[parts.length - 2];
        r.param = new double[parts.length - 2];
        for (int i = 0; i < r.param.length; i++) {
            String[] value = parts[i + 2].split("=", 2);
            r.param_name[i] = value[0];
            r.param[i] = Double.parseDouble(value[1]);
        }
        return r;
    }

    public static void main(String[] args) throws IOException, InterruptedException {
        new JobsCollector(new JobsCollector.Settings(System.getenv()), new CollectorFromLines()).run();
    }
}
