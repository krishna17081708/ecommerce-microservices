#!/bin/sh
# One topic per producing service. Every message key is the order id, so all events of one order
# land in the same partition and are read in order. 3 partitions = up to 3 consumers per group in parallel.
set -eu

BOOTSTRAP=kafka:9092
for topic in order.events inventory.events payment.events; do
  /opt/kafka/bin/kafka-topics.sh --bootstrap-server "$BOOTSTRAP" --create --if-not-exists \
    --topic "$topic" --partitions 3 --replication-factor 1
done
/opt/kafka/bin/kafka-topics.sh --bootstrap-server "$BOOTSTRAP" --list
