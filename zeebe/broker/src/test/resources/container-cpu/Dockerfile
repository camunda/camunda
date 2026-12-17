FROM eclipse-temurin:21-jdk-noble
WORKDIR /src
COPY src/main/java/io/camunda/zeebe/broker/partitioning/ContainerCpuCapacity.java io/camunda/zeebe/broker/partitioning/ContainerCpuCapacity.java
COPY src/test/java/io/camunda/zeebe/broker/partitioning/ContainerCpuCapacityProbe.java io/camunda/zeebe/broker/partitioning/ContainerCpuCapacityProbe.java
RUN javac -d /app io/camunda/zeebe/broker/partitioning/ContainerCpuCapacity.java io/camunda/zeebe/broker/partitioning/ContainerCpuCapacityProbe.java
ENTRYPOINT ["java", "-cp", "/app", "io.camunda.zeebe.broker.partitioning.ContainerCpuCapacityProbe"]
