import lia.Monitor.monitor.DataReceiver;

/** Where the results come from: MonALISA (MonalisaSource), or in the tests a list of lines. */
interface Source {
    /** Returns once it has subscribed; the results then come in threads of the source's own. */
    void start(DataReceiver receiver) throws Exception;

    /** Nothing has come for a while: whatever is between us and the data, leave it and take another way. */
    void otherProxy();
}
