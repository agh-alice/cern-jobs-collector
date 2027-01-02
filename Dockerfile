# The inherited collector's image, unchanged, plus our own classes in /app/fetcher and OpenTelemetry's libraries in
# /app/otel, the large image: its Java, its JAliEn library. groundnuty/mlclient:66ff27d on Docker Hub, linux/amd64 only
# (docs/chart.md).
FROM groundnuty/mlclient@sha256:6a254de3263160ada63b9ecf9ab9e601a38950081acd22579241e4b7390ca06d AS base

FROM base AS build
# OpenTelemetry's Java SDK and its OTLP exporter over the Java machine's own HTTP client, for the paths
# (docs/decisions/0014). Each with its checksum: nothing but these files can get in. Not in lib/, where the collectors would
# take them.
ADD --checksum=sha256:07b12d0c436f71f70e3fdedd7b91620e8efb3b3202ca3a6309a297d1ed28e087 \
    https://repo1.maven.org/maven2/io/opentelemetry/opentelemetry-api/1.69.1/opentelemetry-api-1.69.1.jar /otel/
ADD --checksum=sha256:bed82fa9aa70db42e8280c3c03e074df0a5de750b7e95110bc82d4f8d418ed77 \
    https://repo1.maven.org/maven2/io/opentelemetry/opentelemetry-common/1.69.1/opentelemetry-common-1.69.1.jar /otel/
ADD --checksum=sha256:2d4e93b221bc6d01ca92bbc33369668e4f1c240eb3c8fc91cb1016af35aa17bb \
    https://repo1.maven.org/maven2/io/opentelemetry/opentelemetry-context/1.69.1/opentelemetry-context-1.69.1.jar /otel/
ADD --checksum=sha256:ba17ffb841ef108a4106c9eb630bc876d6d48d1f99df636790b9bbc22dd13925 \
    https://repo1.maven.org/maven2/io/opentelemetry/opentelemetry-exporter-common/1.69.1/opentelemetry-exporter-common-1.69.1.jar /otel/
ADD --checksum=sha256:818d8ad64ba7fa511c736f61039b7d66471f0811dbe7f3b8cb7f18a3bba67486 \
    https://repo1.maven.org/maven2/io/opentelemetry/opentelemetry-exporter-otlp/1.69.1/opentelemetry-exporter-otlp-1.69.1.jar /otel/
ADD --checksum=sha256:2e8d560299a9c5c3a3c3140b3f11854ee95fe9bfb855ed3d7887ebeed4b11c8e \
    https://repo1.maven.org/maven2/io/opentelemetry/opentelemetry-exporter-otlp-common/1.69.1/opentelemetry-exporter-otlp-common-1.69.1.jar /otel/
ADD --checksum=sha256:ef2a4a3a2253f1cb146210cc3e555eadb78b5ce9ac348d0c3006d609a6a5eb95 \
    https://repo1.maven.org/maven2/io/opentelemetry/opentelemetry-exporter-sender-jdk/1.69.1/opentelemetry-exporter-sender-jdk-1.69.1.jar /otel/
ADD --checksum=sha256:06f5498daf68a7eb03f04c72aac61601285fe8e46e5f3c7f43623872a407ed9e \
    https://repo1.maven.org/maven2/io/opentelemetry/opentelemetry-sdk/1.69.1/opentelemetry-sdk-1.69.1.jar /otel/
ADD --checksum=sha256:cdc6882990d1b8d16bec16915468397dea50f91c43e1462feeab8410efc92d50 \
    https://repo1.maven.org/maven2/io/opentelemetry/opentelemetry-sdk-common/1.69.1/opentelemetry-sdk-common-1.69.1.jar /otel/
ADD --checksum=sha256:bc4ec2554dece869b2f15e7dfec7ec3130314686519a78ad4fb828d936fc558c \
    https://repo1.maven.org/maven2/io/opentelemetry/opentelemetry-sdk-extension-autoconfigure/1.69.1/opentelemetry-sdk-extension-autoconfigure-1.69.1.jar /otel/
ADD --checksum=sha256:97443550e2ae6b1ae95f7d6ff9f193f58483468f1c748b5b8413db95161e0285 \
    https://repo1.maven.org/maven2/io/opentelemetry/opentelemetry-sdk-extension-autoconfigure-spi/1.69.1/opentelemetry-sdk-extension-autoconfigure-spi-1.69.1.jar /otel/
ADD --checksum=sha256:1adb147bd83bba9b15ff5dba8747b981a2afa2e2c31e7c47afe25cfc1652077e \
    https://repo1.maven.org/maven2/io/opentelemetry/opentelemetry-sdk-logs/1.69.1/opentelemetry-sdk-logs-1.69.1.jar /otel/
ADD --checksum=sha256:5f5568388fad080e9fd69245e4d8c9c7cd3f54385d024a462ab3b06d5be8543f \
    https://repo1.maven.org/maven2/io/opentelemetry/opentelemetry-sdk-metrics/1.69.1/opentelemetry-sdk-metrics-1.69.1.jar /otel/
ADD --checksum=sha256:e755af8761e62ca5ae459bcfb2822f2e851eefc20ea0c13c8abed67bf8b219c1 \
    https://repo1.maven.org/maven2/io/opentelemetry/opentelemetry-sdk-trace/1.69.1/opentelemetry-sdk-trace-1.69.1.jar /otel/
# What MonALISA's directory and proxies answer with refers to classes that its client does not bring along: these three files have
# them (docs/decisions/0015). By their checksums: if CERN changes one, the build stops, and the old one is in our last image.
ADD --checksum=sha256:2975f4da8a09de2df380b49c5f80685b381b08c5088b43fc2fef198ed3137854 \
    http://monalisa.cern.ch/JINI_ML_DL/ser_dl/reggie-dl.jar /jini/
ADD --checksum=sha256:78746504b350e3a6c3596ed19e339335c879b058313de2a0b12e917ef45706b4 \
    http://monalisa.cern.ch/JINI_ML_DL/ser_dl/jsk-dl.jar /jini/
ADD --checksum=sha256:9f8528c137680c87e720c0e591c46d8c1ffd87024fad65ab091214077e4f9dc0 \
    http://monalisa.cern.ch/MONALISA/PROXY_ML/dl/ClientsFarmProxy-dl.jar /jini/
COPY src /src
RUN chmod -R a+rX /otel /jini && javac -Xlint:all,-processing,-path -Werror -d /fetcher -cp "bin:lib/*:/otel/*" /src/*.java

# The new collector's own image (--target collector, pushed as <tag>-collector): a current Java 11 runtime, our classes,
# OpenTelemetry's libraries, the library's security policy, and of the inherited image only the jars the program needs. Its tests run against exactly
# this, and tests/test_collector_image.py finds every class that the program and MonALISA's client refer to. Still Java 11:
# the libraries are of 2018 and use the security manager. lazyj.jar and backport-util-concurrent.jar are left out: nothing
# refers to a class that only they have. The last stage stays the large image, which `docker build` makes without --target.
FROM eclipse-temurin:11-jre-noble@sha256:f2b938d7433b93447f3382ab3b8944dead84eac8f007ac169d91a086ae7b5be4 AS collector
WORKDIR /app
COPY --from=base /app/conf/policy.all conf/
COPY --from=base /app/lib/JStoreClient.jar /app/lib/ML_WS.jar /app/lib/MSRC_WEB.jar /app/lib/alien-users.jar \
    /app/lib/jini-core.jar /app/lib/jini-ext.jar /app/lib/postgresql-42.4.0.jar lib/
COPY --from=build /fetcher fetcher/
COPY --from=build /otel otel/
COPY --from=build /jini jini/
USER 65534:65534

FROM base
COPY --from=build /fetcher /app/fetcher
COPY --from=build /otel /app/otel
