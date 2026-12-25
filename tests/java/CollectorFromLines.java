import lia.Monitor.monitor.DataReceiver;
import lia.Monitor.monitor.Result;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;

/**
 * The collector with lines on its standard input where MonALISA would be. A line is one result: the time in milliseconds,
 * the node, then name=value, separated by tabs; `cluster=` and `farm=` are not values but where it comes from. The line
 * `null` is no result at all, `die` lets a thread die as one of the library's might, and `print` prints as it does. What MonalisaSource would do about
 * a silence is only said here: the test decides what comes afterwards.
 */
public final class CollectorFromLines implements Source {
    @Override
    public void start(DataReceiver receiver) {
        Thread lines = new Thread(() -> {
            try (BufferedReader in = new BufferedReader(new InputStreamReader(System.in, StandardCharsets.UTF_8))) {
                for (String line; (line = in.readLine()) != null;) {
                    if (line.equals("print")) {
                        System.out.println("as the library prints about its connections");
                    } else if (line.equals("die")) {
                        new Thread(() -> {
                            throw new IllegalStateException("as a thread of the library might");
                        }, "of-the-library").start();
                    } else receiver.addResult(line.equals("null") ? null : result(line));
                }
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
        List<String> names = new ArrayList<>();
        List<Double> values = new ArrayList<>();
        for (int i = 2; i < parts.length; i++) {
            String[] value = parts[i].split("=", 2);
            if (value[0].equals("cluster")) r.ClusterName = value[1];
            else if (value[0].equals("farm")) r.FarmName = value[1];
            else {
                names.add(value[0]);
                values.add(Double.parseDouble(value[1]));
            }
        }
        r.param_name = names.toArray(new String[0]);
        r.param = values.stream().mapToDouble(Double::doubleValue).toArray();
        return r;
    }

    public static void main(String[] args) throws IOException, InterruptedException {
        new JobsCollector(new JobsCollector.Settings(System.getenv()), new CollectorFromLines()).run();
    }
}
