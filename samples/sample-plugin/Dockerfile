FROM eclipse-temurin:25-jre-alpine
WORKDIR /app
COPY samples/sample-plugin/build/install/sample-plugin/lib lib
USER 1000
EXPOSE 9100
ENTRYPOINT ["java", "-cp", "lib/*", "com.yorel.muxon.sample.SamplePlugin"]
