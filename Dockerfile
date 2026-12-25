# The inherited collector's image, unchanged, plus our own classes in /app/fetcher, the large image: its Java, its
# JAliEn library. groundnuty/mlclient:66ff27d on Docker Hub, linux/amd64 only (docs/chart.md).
FROM groundnuty/mlclient@sha256:6a254de3263160ada63b9ecf9ab9e601a38950081acd22579241e4b7390ca06d AS base

FROM base AS build
COPY src /src
RUN javac -Xlint:all,-processing,-path -Werror -d /fetcher -cp "bin:lib/*" /src/*.java

# The new collector's own image (--target collector, pushed as <tag>-collector): a current Java 11 runtime, our classes,
# the library's security policy, and of the inherited image only the jars the program needs. Its tests run against exactly
# this, and tests/test_collector_image.py finds every class that the program and MonALISA's client refer to. Still Java 11:
# the libraries are of 2018 and use the security manager. lazyj.jar and backport-util-concurrent.jar are left out: nothing
# refers to a class that only they have. The last stage stays the large image, which `docker build` makes without --target.
FROM eclipse-temurin:11-jre-noble@sha256:f2b938d7433b93447f3382ab3b8944dead84eac8f007ac169d91a086ae7b5be4 AS collector
WORKDIR /app
COPY --from=base /app/conf/policy.all conf/
COPY --from=base /app/lib/JStoreClient.jar /app/lib/ML_WS.jar /app/lib/MSRC_WEB.jar /app/lib/alien-users.jar \
    /app/lib/jini-core.jar /app/lib/jini-ext.jar /app/lib/postgresql-42.4.0.jar lib/
COPY --from=build /fetcher fetcher/
USER 65534:65534

FROM base
COPY --from=build /fetcher /app/fetcher
