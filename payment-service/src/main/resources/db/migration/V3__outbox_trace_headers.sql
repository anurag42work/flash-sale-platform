-- Step 4.2: the trace that wrote the event (W3C traceparent + baggage, as header name -> value). OutboxRelay
-- continues that trace when it publishes, so one order is one trace across the outbox and Kafka.
-- NULL for rows written before this migration or with tracing off: the relay then starts a new trace.
ALTER TABLE outbox ADD COLUMN trace_headers jsonb NULL;
