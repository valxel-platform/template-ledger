package com.valxel.worker.probe;

import com.valxel.worker.events.Event;
import com.valxel.worker.events.EventHandler;
import com.valxel.worker.events.InvalidEventException;
import com.valxel.worker.events.Position;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Component;

/**
 * A test-only handler the platform's own tests drive (ordering, duplicates, dead letters, traces,
 * metrics), so they keep working in a repo made from this template, which starts without the
 * example feature (.valxel/examples.yaml). valxel.probe.saved.v1 becomes a row in {@code probes}
 * (src/test/resources/db/migration), moving forward only.
 */
@Component
public class ProbeSavedHandler implements EventHandler {

    public static final String TYPE = "valxel.probe.saved.v1";

    private final JdbcClient jdbc;

    public ProbeSavedHandler(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    @Override
    public String type() {
        return TYPE;
    }

    @Override
    public void apply(Event event, Position at) {
        String id = event.dataText("id");
        if (event.subject() != null && !event.subject().isBlank() && !event.subject().equals("probe/" + id)) {
            throw new InvalidEventException(TYPE + " subject doesn't match data.id");
        }
        Instant time = event.time() == null ? Instant.now() : event.time();
        jdbc.sql("""
                        insert into probes (id, name, message, event_id, source_partition, source_offset, updated_at)
                        values (:id, :name, :message, :eventId, :partition, :offset, :time)
                        on conflict (id) do update set
                            name = excluded.name,
                            message = excluded.message,
                            event_id = excluded.event_id,
                            source_partition = excluded.source_partition,
                            source_offset = excluded.source_offset,
                            updated_at = excluded.updated_at
                        where probes.source_offset < excluded.source_offset""")
                .param("id", id)
                .param("name", event.dataText("name"))
                .param("message", event.dataText("message"))
                .param("eventId", event.id())
                .param("partition", at.partition())
                .param("offset", at.offset())
                .param("time", OffsetDateTime.ofInstant(time, ZoneOffset.UTC))
                .update();
    }
}
