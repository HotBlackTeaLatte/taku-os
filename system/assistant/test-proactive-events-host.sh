#!/bin/bash
# Host tests for the proactive event bus: engine semantics, file store, TaskBroker jobs and Harness context.
set -euo pipefail
cd "$(dirname "$0")/../.."
source scripts/android-env.sh
task_out="$PWD/out/proactive-events-host"
task_json="${TAKU_TEST_JSON_JAR:-$PWD/out/ime-replies-host/json-20240303.jar}"
if [ ! -f "$task_json" ]; then bash system/assistant/test-confirmation-host.sh; fi
rm -rf "$task_out/classes"
mkdir -p "$task_out/classes"
"$JDK/bin/javac" --release 17 -cp "$task_json" -d "$task_out/classes" \
 system/assistant/broker/org/agentos/lab/ProactiveCron.java \
 system/assistant/broker/org/agentos/lab/ProactiveEventBus.java \
 system/assistant/broker/org/agentos/lab/ProactiveEventContext.java \
 system/assistant/broker/org/agentos/lab/ProactiveEventJobs.java \
 system/assistant/broker/org/agentos/lab/ProactiveEventStore.java \
 system/assistant/broker/org/agentos/lab/ProactiveEvents.java \
 system/assistant/tests/org/agentos/lab/ProactiveEventBusTest.java \
 system/assistant/tests/org/agentos/lab/ProactiveEventsTest.java
"$JDK/bin/java" -cp "$task_out/classes:$task_json" org.agentos.lab.ProactiveEventBusTest
"$JDK/bin/java" -cp "$task_out/classes:$task_json" org.agentos.lab.ProactiveEventsTest
