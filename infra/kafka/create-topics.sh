#!/bin/sh
# One topic per producing service. Every message key is the order id, so all events of one order
# land in the same partition and are read in order. 3 partitions = up to 3 consumers per group in parallel.
# Each topic has a dead-letter twin (<topic>.DLT, since M4) for records a consumer gave up on. It needs the same number
# of partitions, because a dead record keeps its partition number.
# auth.events (M8.5) carries account events (UserRegistered); its key is the user id, not an order id.
set -eu

BOOTSTRAP=kafka:9092
for topic in order.events inventory.events payment.events auth.events \
             order.events.DLT inventory.events.DLT payment.events.DLT auth.events.DLT; do
  /opt/kafka/bin/kafka-topics.sh --bootstrap-server "$BOOTSTRAP" --create --if-not-exists \
    --topic "$topic" --partitions 3 --replication-factor 1
done
/opt/kafka/bin/kafka-topics.sh --bootstrap-server "$BOOTSTRAP" --list
