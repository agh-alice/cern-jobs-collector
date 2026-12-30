import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * The paths: the way of one question to CERN and what comes of it, of a write and of a look at the database, and in the
 * collector of each batch of changes that is written and of each rare thing, as spans of OpenTelemetry
 * (docs/decisions/0014). This is all that the rest of the programs sees of them. Unless an OTLP endpoint is set, nothing here
 * does anything and no class of OpenTelemetry is loaded; where one is, OtelSpans records.
 *
 * What a span may say is in Key, and nowhere else: numbers of jobs, kinds, counts, bytes, seconds, sorts, the computing
 * element. No text of a trace, no description, user, path or file name, and no message of an exception: the repository is
 * public, and a path is read by more people than the rows. The sort of an error is Log.sort's.
 */
final class Spans {
    /** The only attributes a span has. tests/fast/test_spans.py holds the list. */
    enum Key {
        KIND("alice.question.kind"), JOBS("alice.question.jobs"), ATTEMPT("alice.question.attempt"), REREAD("alice.question.reread"),
        BACKLOG("alice.question.backlog"), WAITED("alice.question.waited_seconds"), RESULT("alice.question.result"),
        IN_VAIN("alice.question.in_vain"), GIVEN_UP("alice.question.given_up"), JOB("alice.job.id"), JOB_IDS("alice.job.ids"),
        ELEMENT("alice.computing_element"), ANSWER_BYTES("alice.answer.bytes"), LISTED("alice.answer.listed"),
        NOT_LISTED("alice.answer.not_listed"), TEXT_PLAIN("alice.text.plain_bytes"), TEXT_PACKED("alice.text.packed_bytes"),
        TEXT_DICTIONARY("alice.text.dictionary"), TEXT_MASKED("alice.text.masked"), TEXT_WITHHELD("alice.text.withheld"),
        ANSWERS("alice.write.answers"), WRITE_JOBS("alice.write.jobs"), WRITE_ROWS("alice.write.rows"),
        WRITE_DROPPED("alice.write.dropped"), WRITE_REFUSED("alice.write.refused"), WRITE_ATTEMPTS("alice.write.attempts"),
        WRITE_WAITED("alice.write.waited_seconds"), LOOK("alice.look"), LOOK_JOBS("alice.look.jobs"),
        RPC_SYSTEM("rpc.system.name"), RPC_METHOD("rpc.method"), SERVER_ADDRESS("server.address"), SERVER_PORT("server.port"),
        PEER_ADDRESS("network.peer.address"), DB_SYSTEM("db.system.name"), DB_NAMESPACE("db.namespace"), DB_TABLE("db.collection.name"),
        PEER("peer.service"),
        DB_STATUS("db.response.status_code"), ERROR_TYPE("error.type"),
        // the collector's: batches of messages by OpenTelemetry's names, and what it has to say of the changes in them
        MESSAGING_SYSTEM("messaging.system.name"), MESSAGING_OPERATION("messaging.operation.name"),
        MESSAGING_TYPE("messaging.operation.type"), MESSAGING_DESTINATION("messaging.destination.name"),
        MESSAGING_COUNT("messaging.batch.message_count"), CHANGES_WAITING("alice.changes.waiting"),
        OLDEST_AGE("alice.changes.oldest_age_seconds"), NEWEST_AGE("alice.changes.newest_age_seconds"),
        OLDEST_WAITED("alice.changes.oldest_waited_seconds"), NEWEST_WAITED("alice.changes.newest_waited_seconds"),
        WRITE_REPEATED("alice.write.repeated"), JOB_INFO_ROWS("alice.job_info.rows"), JOB_INFO_OWED("alice.job_info.owed"),
        SILENCE_SECONDS("alice.silence.seconds"), SILENCE_DEAF("alice.silence.deaf"), GAP_SECONDS("alice.gap.seconds"),
        CHANGES_LOST("alice.changes.lost"), CHANGES_DROPPED("alice.changes.dropped"), PAST_JOINED("alice.past.joined"),
        PAST_AMBIGUOUS("alice.past.ambiguous"), REFUSED_REASON("alice.refused.reason"), REFUSED_COUNT("alice.refused.count"),
        PARTITIONS("alice.partitions.dropped");

        final String name;

        Key(String name) {
            this.name = name;
        }
    }

    /** What is made the current one while it is open. */
    interface In extends AutoCloseable {
        @Override
        void close();
    }

    /**
     * One span, or none: this is what there is where paths are off, and every method of it does nothing. OtelSpans has one that
     * records. A span is used by one thread at a time, and handed from thread to thread with what it is about.
     */
    static class Span implements AutoCloseable {
        static final Span NONE = new Span();
        /** The first of a path that is not recorded, and everything below it: nobody is asked for a span of theirs. */
        static final Span UNSAMPLED = new Span();

        Span set(Key key, String value) {
            return this;
        }

        Span set(Key key, long value) {
            return this;
        }

        Span set(Key key, double value) {
            return this;
        }

        Span set(Key key, boolean value) {
            return this;
        }

        Span set(Key key, long[] values) {
            return this;
        }

        /** Status ERROR. @param type error.type: the class of an exception, or a word of ours; @param why or null */
        Span failed(String type, Throwable why) {
            return this;
        }

        final Span failed(String type) {
            return failed(type, null);
        }

        final Span failed(Throwable why) {
            return failed(why.getClass().getName(), why);
        }

        /** Whom it talks to, by the name that the setting gives this address; nothing where it gives none. */
        final Span towards(String host) {
            String name = peers.get(host);
            return name == null ? this : set(Key.PEER, name);
        }

        /** Whether it is being recorded: then what it says can be found. */
        boolean recorded() {
            return false;
        }

        /** For the end of a log line about a job: the ids of its path, or nothing. */
        String ids() {
            return "";
        }

        /** Ends it at this time, by System.nanoTime(). A span that has ended stays as it is. */
        void end(long nanos) {
        }

        final void end() {
            if (this != NONE && this != UNSAMPLED) end(System.nanoTime());
        }

        @Override
        public final void close() {
            end();
        }

        /** A span of which this one is the parent. */
        final Span child(String name) {
            return child(name, System.nanoTime());
        }

        /** The same, begun at `nanos`, by System.nanoTime(). */
        final Span child(String name, long nanos) {
            return this == NONE ? NONE : start(name, false, this, nanos, List.of());
        }

        /** Makes it the current one, of which begin() begins children, until closed. */
        final In in() {
            if (this == NONE) return AS_BEFORE; // paths are off, and no other is ever current
            Span before = CURRENT.get();
            CURRENT.set(this);
            return () -> CURRENT.set(before);
        }
    }

    /** What records: OtelSpans, where paths are on. */
    abstract static class Recorder {
        /**
         * @param client whether it is a call to a server
         * @param parent Span.NONE: a path of its own
         * @param nanos when it began, by System.nanoTime()
         * @param links what a write is for
         */
        abstract Span begin(String name, boolean client, Span parent, long nanos, List<Span> links);

        /** A span that takes a batch of messages and processes it: the first of a path of its own. */
        Span consume(String name) {
            return begin(name, false, Span.NONE, System.nanoTime(), List.of());
        }

        /** Sends what waits, briefly, and takes nothing more: for a program that ends. */
        void end() {
        }

        /** {spans that have ended, sent, not taken by the receiver} */
        abstract long[] counts();

        /** Turns paths off for good. It is called with the memory full, too, and waits for nothing. */
        abstract void stop(Throwable why);
    }

    private static final In AS_BEFORE = () -> { };
    private static final ThreadLocal<Span> CURRENT = ThreadLocal.withInitial(() -> Span.NONE);
    private static volatile Recorder recorder; // null: paths are off
    // set by open(), before the threads
    private static volatile Map<String, String> peers = Map.of(); // names by address
    private static volatile String databaseHost = "";
    private static volatile String database = "";

    private Spans() {
    }

    /**
     * Turns paths on where an OTLP endpoint is set, by OpenTelemetry's variables; without one nothing is loaded. Whatever is
     * wrong with them or with the libraries, the program goes on without paths.
     */
    static void open(Map<String, String> env) {
        open(env, "job-details-fetcher", true);
    }

    /**
     * @param service the name of the program in the paths, where OTEL_SERVICE_NAME does not give another
     * @param atExit whether what waits is sent by a shutdown hook of its own; false: the program calls end() when it has done
     * what it has to do at its end, as hooks run side by side
     */
    static void open(Map<String, String> env, String service, boolean atExit) {
        boolean endpoint = !env.getOrDefault("OTEL_EXPORTER_OTLP_ENDPOINT", "").isBlank() || !env.getOrDefault("OTEL_EXPORTER_OTLP_TRACES_ENDPOINT", "").isBlank();
        if (!endpoint || env.getOrDefault("OTEL_SDK_DISABLED", "").equalsIgnoreCase("true")) return;
        try {
            peers = names(env.getOrDefault("OTEL_INSTRUMENTATION_COMMON_PEER_SERVICE_MAPPING", ""));
            databaseHost = env.getOrDefault("POSTGRES_HOST", "");
            database = env.getOrDefault("POSTGRES_DB", "");
            OtelSpans.open(service, atExit);
        } catch (Exception | LinkageError e) {
            Log.line("no paths: %s", Log.sort(e));
        }
    }

    /**
     * address=name, separated by commas: the setting of OpenTelemetry's Java agent, whose names are what a map of services
     * shows. peer.service, which it sets, is deprecated in the registry, and is what the tools read (docs/decisions/0014).
     */
    static Map<String, String> names(String setting) {
        Map<String, String> names = new HashMap<>();
        for (String one : setting.split(",")) {
            int is = one.indexOf('=');
            if (is < 0 || one.substring(0, is).isBlank() || one.substring(is + 1).isBlank()) continue;
            names.put(one.substring(0, is).strip(), one.substring(is + 1).strip());
        }
        return names;
    }

    /** null: nothing is recorded any more */
    static void recordWith(Recorder with) {
        recorder = with;
    }

    /** For a program that ends and has opened without a hook of its own: sends what waits, for a moment at most. */
    static void end() {
        Recorder now = recorder;
        if (now != null) now.end();
    }

    /** For what goes wrong with paths outside the recorder: they are turned off, and the program goes on. */
    static void stop(Throwable why) {
        Recorder now = recorder;
        if (now != null) now.stop(why);
    }

    /** null where paths are off; else Recorder.counts */
    static long[] counts() {
        Recorder now = recorder;
        return now == null ? null : now.counts();
    }

    static boolean on() {
        return recorder != null;
    }

    /** A batch of messages that is taken and processed: a path of its own. */
    static Span consume(String name) {
        Recorder now = recorder;
        return now == null ? Span.NONE : now.consume(name);
    }

    static Span current() {
        return CURRENT.get();
    }

    /** A child of the current span, or where there is none the first of a path. */
    static Span begin(String name) {
        return start(name, false, CURRENT.get(), System.nanoTime(), List.of());
    }

    /** The same of a call to a server. */
    static Span call(String name) {
        return call(name, System.nanoTime());
    }

    static Span call(String name, long nanos) {
        return start(name, true, CURRENT.get(), nanos, List.of());
    }

    /** The same of a call to the database. @param table that it is about; null: none */
    static Span database(String name, String table) {
        return database(name, table, System.nanoTime());
    }

    static Span database(String name, String table, long nanos) {
        Span span = call(name, nanos);
        if (!span.recorded()) return span;
        span.set(Key.DB_SYSTEM, "postgresql").set(Key.DB_NAMESPACE, database).towards(databaseHost);
        return table == null ? span : span.set(Key.DB_TABLE, table);
    }

    /** The first of a path of its own, linked to those that it is for. */
    static Span linked(String name, List<Span> links) {
        return start(name, false, Span.NONE, System.nanoTime(), links);
    }

    private static Span start(String name, boolean client, Span parent, long nanos, List<Span> links) {
        if (parent == Span.UNSAMPLED) return Span.UNSAMPLED;
        Recorder now = recorder;
        return now == null ? Span.NONE : now.begin(name, client, parent, nanos, links);
    }
}
