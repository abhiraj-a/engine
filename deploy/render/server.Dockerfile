# One application server for the hosted (Render) deployment. The source is compiled at build
# time, so the small hosted machine does not compile it on every start.
FROM eclipse-temurin:21-jdk AS build
WORKDIR /src
COPY AppServer.java .
RUN javac -d /out AppServer.java

FROM eclipse-temurin:21-jre
RUN useradd --system --uid 10001 app
COPY --from=build /out /app
USER app
ENV JAVA_TOOL_OPTIONS="-Xmx96m -XX:+UseSerialGC -XX:TieredStopAtLevel=1 -Xss512k"
CMD ["sh", "-c", "exec java -cp /app AppServer --port ${PORT:-10000} --name ${SERVER_NAME:-server} --workers ${WORKERS:-4} --work-ms ${WORK_MS:-6} --io-ms ${IO_MS:-3}"]
