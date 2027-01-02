# 15. Every class the collector runs is in its image

Status: accepted, 2 January 2027.

**Context.** MonALISA's client speaks Jini: its directory and its proxies answer with Java objects, and an object can name an address where its class is to be found. Some of these classes are not in the client's own jars. Java left such loading out [of version 24 on](https://bugs.openjdk.org/browse/JDK-8338412), together with the security manager ([why](https://docs.oracle.com/en/java/javase/25/security/security-manager-is-permanently-disabled.html)); the collector runs on Java 11, as the library needs it.

**Decision.** What runs is what was tested and released, so:

- The three files with these classes (Jini's `reggie-dl.jar` and `jsk-dl.jar`, MonALISA's `ClientsFarmProxy-dl.jar`) are in the collector's image, in `jini/`, each by its checksum, last on the class path: only for what nothing before them has.
- `LocalClasses` takes classes from the class path alone, whatever address an answer names. It is a `RMIClassLoaderSpi`, [the place Java has for this](https://docs.oracle.com/en/java/javase/11/docs/api/java.rmi/java/rmi/server/RMIClassLoader.html), and the program sets it itself.
- MonALISA's client does not ask public time servers (`lia.util.ntp.enabled=false`).

**Tried** on 2 January 2027 with the real stream, the collector's image and nothing else changed: with the three files 1,826 changes in two whole minutes, the same 1,826 as in the table; without them not one, as the directory's answer cannot be read.

**What follows.**

- The collector needs these ways out, and no web address: `monalisa.cern.ch` 4160 and 8765 (the directory), a proxy's 6001, the database, DNS, and the receiver of the paths if there is one.
- **If CERN changes its directory or its proxies to classes we do not have,** the log says `MonALISA answers with a class that this image does not have`, and a collector that starts then does not become ready; those that run go on. Then the new files go into the image, looked at first.
- The build takes the files from CERN's server. If they are gone or changed there, it stops; the ones we had are in the last released image.
