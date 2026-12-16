MVNW = ../../mvnw -pl .

all: build test

.PHONY: build
build:
	$(MVNW) clean package -DskipTests -DskipChecks

.PHONY: clean
clean:
	$(MVNW) -am clean

.PHONY: test
test:
	$(MVNW) -am clean test -DskipChecks

.PHONY: check
check:
	$(MVNW) -am package

.PHONY: starter
starter: build
	java -jar target/camunda-load-tester-*-exec.jar --spring.profiles.active=starter

.PHONY: worker
worker: build
	java -jar target/camunda-load-tester-*-exec.jar --spring.profiles.active=worker

# Optional: push to this exact image (e.g. IMAGE=registry.example.com/worker:my-tag)
# instead of the default ${docker.registry}/<name>:SNAPSHOT from the pom.
IMAGE ?=
JIB_IMAGE = $(if $(IMAGE),-Dimage=$(IMAGE))

.PHONY: docker-starter
docker-starter: install-deps
	$(MVNW) jib:build -Pstarter $(JIB_IMAGE)

.PHONY: docker-worker
docker-worker: install-deps
	$(MVNW) jib:build -Pworker $(JIB_IMAGE)

# Builds and installs the modules the load tester depends on (for example the Java client),
# like the load test workflow does, so the image carries the client of this checkout and not
# a copy cached in ~/.m2.
.PHONY: install-deps
install-deps:
	../../mvnw -f ../../pom.xml -pl load-tests/load-tester -am clean install -DskipTests -DskipChecks -P\!include-optimize
