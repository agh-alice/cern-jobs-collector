# 13. The text of each job's trace is kept, masked and packed

2026-12-28, accepted. Not live until the proof of the mask on real texts is done.

**Situation.** CERN deletes a trace after 5 days. The fetcher reads each one, keeps from it the row of `trace` and the course ([decision 11](0011-the-course-of-cpu-memory-and-disk.md)), and dropped the rest. The text is to be kept, as something a model can be trained on: in the lake plain, in `landing` on its way only. It is written by any program of any user of the Grid, and CERN's own programs print into it what gives access to files.

**Decision.** `trace_text`, one row a job, written in the statement that writes the row of `trace`, replaced as a whole, never deleted; its dictionaries in `trace_text_dictionary`. In order:

1. **At most 524,288 bytes of UTF-8** (512 KiB). Of 9,785 real texts, by their length (28 December 2026), 99% were under 20 kB and the longest had 354 kB; 15 had 310 to 355 kB. Those are no floods of one line but jobs that CERN had put back up to 26 times, with what each run did: a limit of 128 KiB, as first asked for so that many long texts of one error could not fill a partition of the lake, would have cut just that. Those who load the table bear 512 KiB, not 1 MiB. Of a longer text the beginning and the end are kept, about half each, cut where a message begins if one does within 16 KiB, else on a whole character, with a line between them that says how many bytes are left out; a tail that begins inside a message begins with its next whole word, as a signed access is one word, of which nothing is to be left without what says what it is. This comes before the mask, which takes each end for itself, so it cannot take that line along. No NUL, no half of a surrogate pair.
2. **An envelope over several messages** withholds the whole text: its header left open in one message, and its end or lines of it in later ones within 20,000 characters, or an end without its header after such lines. The mask takes one message at a time, and of such pieces the short last lines get past it and past the second net (`src/Envelopes.java`, on the raw text).
3. **The mask** (`src/Mask.java`) comes next. It is the one that was tried on real texts, frozen: a test holds its checksum, and a change needs a new proof.
4. **What is left out** is what `trace_usage` gives back: the lines of the course of the last run but its first, one rule with `Usage`, and of those only the ones whose two fields that no list has say what CERN's agent makes them of (`FRUNTIME` the `RUNTIME` as hours, `RESOURCEUSAGE` the CPU time by the processor's speed, 0.02 off at most); of like lines the later go. The lines go first, before a text is judged too long. A text is made once: without them, or with them while `trace_usage` is switched off or has been found to refuse. So a course refused for one job takes its lines along (none so far), and so do the courses of the batch that finds the table refusing.
5. **A second net:** what is left is searched by kinds (`src/Secrets.java`), those of the search beside the mask and what a review found that both let through: a masked value counts as done only where a blank, a quote or the end follows the mask (the mask stops at `;`, `,`, `&` and at a blank in quotes); quotes and backslashes around a name, `-` in it, `--token VALUE`, `authorization` and `cookie`, macaroons, `%3D` and `%0a`; and what the mask leaves where an envelope is cut: a line of nothing but base64 needs no digit here, and beside a line that is masked as a whole it needs no length. When in doubt it finds: a text too many withheld is no harm while they are under 1 in 100. If it finds one, the line `text withheld: KIND` is written instead, and counted.
6. **Packed** with `java.util.zip.Deflater`, level 9, with a preset dictionary ([zlib](https://zlib.net/manual.html)), and the md5 of the unpacked bytes. The loader reads it with Python's `zlib.decompressobj(zdict=words)`.

**Never at the cost of a row of `trace` or of a course.** A text that cannot be made, or that the database refuses, is written as the line `text not kept: could not be made` (an empty text says that nothing was left); if that line is refused too, there is no row. A table that is missing, may not be written or refuses even that line is left alone for a minute. Courses and texts are tried apart, so that neither loses the other. A text is made in threads of its own, so that no connection to CERN waits for it; where all of them are busy, one waits for a place 5 s at most, and the trace then goes with that line. While the fetcher has not yet seen whether there is a dictionary, it looks every second, and counts the traces as written without their text.

**Of memory** an answer of CERN's can take 64 MB: of a text far too long only the two ends are ever copied, and the answer that waits for the database holds its packed bytes, and no line of the trace. The pod asks for a whole processor.

## What gives access

CERN's programs print the whole command of a failed copy, with the access envelopes behind `authz=`: one in 50 to 900 texts has them, in bursts. **They give access to files, so nothing of them may be kept:** an envelope goes from its header to its end, and of one that is not whole everything to the end of the message, or from its beginning. A cut of the shortening leaves such pieces, which go the same way. The signed part behind `signature=` goes, and the name and place of the file stay. Passwords, tokens, keys and long random texts were not found in real texts and are masked all the same. A destination of MonALISA's library can carry a password, which is masked.

**The address of a job at an ARC computing element** (`gsiftp://` or `http(s)://`, a host, `/jobs/` or `/arex/`, and an id of some 54 letters and digits) is no secret, but the second net took it for base64 and withheld the text: 12 of 19,688 real texts (0.06%, 28 December 2026), all of that one shape, and they would have been every text of such a site. So the id is masked, by a rule of its own behind the mask (`TraceText`), and the text is kept. The second net stays as it was. The rule applies only where the id ends: at a blank, a quote or the end of the text, one mark of punctuation before them at most. Of a longer token that only begins so, what follows would stand behind the mark and pass for done with.

**The proof** of the mask: on made-up envelopes begun and cut off at every place and written in seven ways, 109,000 cases, nothing is left (`tests/java/Cut.java`); on real texts, masked in the fetcher's pod where they are read and only counted, an earlier form of the mask had touched 309 of 40,504 and nothing was left behind it. A form before this one left pieces in 2 of 24,330: hence the rule about envelopes that are not whole, and the second net.

**The proof of the whole way** is a harder one: real envelopes, begun and cut off at many places in the pod where they pass, and with other messages in between. In 9,200 cuts the mask alone left once 49 characters of one line, as it takes a line of base64 only where there is a digit in it (22 of 180,000 made-up pieces have none, and all got through both nets). Hence the two kinds for that in the second net: with them nothing is left of the 180,000, and of made-up envelopes cut at 125,400 places no sign and never more than 39 characters in a row. The same count with real ones comes before a dictionary is made; a change of `Mask`, `Secrets`, `Envelopes` or `TraceText` needs it anew.

Five kinds of the second net, as the search beside the mask had them, took a time that grew with the square of the length on texts made to hurt: 53 s for 100 kB of `secretsecret...`, hours for a mebibyte. Their parts are bounded here, at the mask's bounds or more. So the second net misses a value behind more than 200 further characters of the word `secret`, `token` or `...key` belongs to, which the one beside the mask would have found. It takes some 11 ms of a processor for a text of 7 kB, and 0.8 s for one of half a megabyte.

## What it costs

Measured on real texts in `landing` (27 December 2026, temporary tables; texts of 6 to 7 kB plain):

| | bytes a row, with key and TOAST | to pack one |
|---|---|---|
| plain, PostgreSQL's lz4 or pglz | 3,132, 2,956 | 0.03, 0.1 ms |
| zstd 19 alone | 1,950 | 6.8 ms |
| **deflate 9 with a dictionary of 32 KB** (zstd's trainer) | **786, on later and longer texts 1,012** | 0.75 ms |
| the same, the dictionary without names | **1,121** on those | |
| zstd 3 with 32, 110, 256 KB | 781, 744, 738 | 0.1 to 0.2 ms |
| zstd 19 with 32, 110, 256 KB | 631, 584, 567 | 8 to 10 ms |

Some 1,120 bytes a row: 13 GB for 14 days in `landing` at 820,000 jobs a day, some 0.2 TB a year in the lake, which the owner has agreed to.

The fetcher's processors: some 30 ms a text of 7 kB (on made-up ones, a shared machine), the mask 10, the two searches 8 each (one with the course's lines, one without), packing 3. At 10 jobs a second a third of a processor, at the busiest hour of 2018 to 2026, 42 a second, some 1.3. A long one costs about 1.4 s (made up, 355 kB); 15 of 9,785 real ones were above 300 kB.

**Why not zstd.** It is one library more on two sides, the fetcher and the loader, for about a quarter less (567 to 631 bytes against 786, at 8 to 10 ms a text; at its fast level no gain at all).

## The dictionary

One, made on purpose by `make trace-text-dictionary`; the fetcher learns nothing by itself, and without one writes no text. It is made of real text behind the mask, so it lies in its table and in the database's backups only, never in this repository. The names of persons, of machines and the numbers of jobs are taken out first. What is left is learnt as zstd's own dictionary builder does it ([COVER](https://github.com/facebook/zstd/blob/dev/lib/dictBuilder/cover.c), after [Liao, Petri, Moffat and Wirth](https://doi.org/10.1145/2872427.2883042)): of each part of the texts the segment whose pieces of 8 bytes are in the most texts, the best at the end, where deflate reaches them with the fewest bits (zlib's manual, `deflateSetDictionary`). Only pieces that stand in at least 5 texts, and in 1 of 200, go in, as [Cloudflare's dictator](https://github.com/vkrasnov/dictator) does with its threshold: a name that the rules do not know stays out unless many texts have it. The whole is searched once more for every kind, those that are no secrets too, and not written if one is in it. A new one gets the next number; none is changed or removed, as the rows name theirs.

**Beside the fetcher.** The program that makes it runs in the fetcher's container: one at a time (a lock), for as long as its input is open (`kubectl exec --stdin`, so that Ctrl-C ends it there too), reading no file above 1 MiB and each only when it has grown, looking 2,000 times a second (the fetcher has a file for a millisecond or so; every 5 ms caught one text in eight); the pod's limit has 512 MiB for it.

**Before it is written** (none can be taken back): the whole is searched once more, and nothing is written if the search finds something, or if an account of a person that the texts name (by a path, or as who inserted a job) stands in it as a word; the later texts, from which the rules have not learnt, count among them. `DRY=1` goes the same way to the end, writes nothing, and says in counts what the first run on real texts has to show.

**When a new one is due.** `packed_mean` says what a later text took packed with it when it was made. `make verify` says so when the texts of a day take a quarter more. No alert.

## Considered

| | |
|---|---|
| zstd's trainer, or dictator | another library or program in the image for what some 60 lines do |
| the text plain in `landing` | some 3,500 bytes a row, 40 GB for 14 days |
| leaving the changes of state out, too | 27 bytes a row in the lake, and the one thing that says when the run began |

## Consequences

- Texts are kept from the first trace after there is a dictionary; CERN has the earlier ones for 5 days only, and none is read again for this.
- With `fetcher.text: false` the tables are not touched: a job that runs again meanwhile keeps the text of its earlier run.
- A dictionary number that the table does not have would refuse every text: none is ever removed.
- Whoever loads `trace_text` further unpacks each and checks its md5; the fetcher writes 524,288 bytes at most.
- A value that a blank divides from its word (`--password`, a blank, the value) can lose it to a cut. It takes a message of more than 16 KiB with the cut just there. `tests/trace_text_pairs.json` has made-up pairs for the tests of both.
- Nothing here deletes from `trace_text`: its rows leave by the retention of `landing`.
