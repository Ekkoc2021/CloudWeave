# Build from the repository root after mvn -f server/pom.xml clean package using an approved JRE 21 image digest.
ARG CW_JRE_IMAGE
FROM ${CW_JRE_IMAGE}
WORKDIR /opt/cloudweave
COPY --chown=65532:65532 server/target/cloudweave-server-*.jar app.jar
USER 65532:65532
EXPOSE 8186
ENTRYPOINT ["java","-XX:MaxRAMPercentage=65.0","-Dfile.encoding=UTF-8","-jar","/opt/cloudweave/app.jar"]
