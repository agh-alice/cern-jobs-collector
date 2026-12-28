-- Of the traces read in the last day: how many, in percent how many have their row in trace_text; the number of the newest
-- dictionary, empty where there is none; the bytes a text of theirs packed with it takes in the mean, and what it took when
-- the dictionary was made (docs/decisions/0013). The empty and the withheld texts count in the first mean, too.
WITH newest AS (SELECT dictionary, packed_mean FROM trace_text_dictionary ORDER BY dictionary DESC LIMIT 1)
SELECT count(*), round(100.0 * count(t.job_id) / nullif(count(*), 0), 1), (SELECT dictionary FROM newest),
       round(avg(octet_length(t.packed)) FILTER (WHERE t.dictionary = (SELECT dictionary FROM newest))),
       (SELECT round(packed_mean) FROM newest)
FROM job_info j JOIN trace USING (job_id) LEFT JOIN trace_text t USING (job_id)
WHERE j.trace_read_at > now() - interval '1 day';
