# 3. CERN's libraries: current, and built from their source

2026-12-25, proposed.

**Situation.** The image carries compiled libraries. The address they were once updated from answers 404.

| Library | Ours | Current source | License |
|---|---|---|---|
| MonALISA client (`JStoreClient.jar`) | March 2018 | [MonALISA-CIT/Monalisa](https://github.com/MonALISA-CIT/Monalisa), last change 2026-11-10; its `build.xml` makes this jar | Apache-2.0 |
| JAliEn (`alien-users.jar`) | November 2022 | [jalien/jalien](https://gitlab.cern.ch/jalien/jalien), tag 2.1.5 of December 2026; `compile.sh users` | GPL-3.0, says [ALICE's build recipe](https://github.com/alisw/alidist/blob/master/jalien.sh) |
| PostgreSQL driver | 42.4.0 | Maven Central | BSD-2-Clause |
| Java | 11.0.16, July 2022 | JAliEn 2.1.5 is compiled for 17 | |

**Proposal.** The image builds both from their source, at a fixed commit and tag, in stages of its own. No jar in Git.

**Before it is accepted**
1. Both build, and all tests pass with them.
2. JAliEn's client and server exchange Java objects. Whether version 2.1.5 understands CERN's servers as well as ours of 2022 does has to be tried with a few questions over one connection, not guessed.
3. The rows are the same as with the old libraries.
