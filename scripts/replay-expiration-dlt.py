#!/usr/bin/env python3
"""Replay a single expiration DLT record at an explicitly selected partition and offset."""

import argparse
import json
import uuid

from confluent_kafka import Consumer, Producer, TopicPartition


def read_failure(bootstrap, topic, partition, offset):
    consumer = Consumer({
        "bootstrap.servers": bootstrap,
        "group.id": "expiration-dlt-manual-" + str(uuid.uuid4()),
        "enable.auto.commit": False,
        "enable.auto.offset.store": False,
        "allow.auto.create.topics": False,
        "auto.offset.reset": "error",
    })
    try:
        consumer.assign([TopicPartition(topic + ".DLT", partition, offset)])
        message = consumer.poll(10)
        if message is None:
            raise SystemExit("No DLT record found within 10 seconds.")
        if message.error():
            raise SystemExit(str(message.error()))
        if message.offset() != offset:
            raise SystemExit("The requested DLT offset no longer contains a record.")
        return message.key(), message.value()
    finally:
        consumer.close()


def validate_record(key, value):
    if key is None or value is None:
        raise SystemExit("The DLT record has no key or payload.")
    try:
        event = json.loads(value)
        message_id = str(uuid.UUID(event["messageId"]))
        fridge = event["payload"]["refrigeratorId"]
        if type(fridge) is not int or fridge <= 0 or key != str(fridge).encode():
            raise ValueError("The refrigerator ID differs from the Kafka key.")
        return message_id
    except (ValueError, TypeError, KeyError) as error:
        raise SystemExit(f"The DLT record is not a valid expiration request. {error}") from error


def replay(args):
    key, value = read_failure(args.bootstrap, args.topic, args.partition, args.offset)
    message_id = validate_record(key, value)
    print(f"Source {args.topic}.DLT partition={args.partition} offset={args.offset} messageId={message_id}")
    if not args.send:
        return
    producer = Producer({
        "bootstrap.servers": args.bootstrap,
        "enable.idempotence": True,
        "message.timeout.ms": 10000,
        "allow.auto.create.topics": False,
    })
    deliveries = []
    producer.produce(args.topic, key=key, value=value, partition=args.partition,
                     on_delivery=lambda error, message: deliveries.append((error, message)))
    if producer.flush(15) or len(deliveries) != 1:
        raise SystemExit("Kafka delivery was not confirmed. Reconcile the original topic before retrying.")
    error, message = deliveries[0]
    if error:
        raise SystemExit(f"Kafka delivery was not confirmed. {error}")
    print(f"Published {message.topic()} partition={message.partition()} offset={message.offset()} messageId={message_id}")


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--bootstrap", required=True)
    parser.add_argument("--topic", required=True, help="Original expiration request topic")
    parser.add_argument("--partition", required=True, type=int)
    parser.add_argument("--offset", required=True, type=int)
    parser.add_argument("--send", action="store_true", help="Publish after inspecting the same arguments without this flag")
    arguments = parser.parse_args()
    if min(arguments.partition, arguments.offset) < 0:
        parser.error("partition and offset must be non-negative")
    replay(arguments)
