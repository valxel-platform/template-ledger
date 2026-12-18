package com.valxel.worker.ledger;

import com.valxel.worker.events.Event;
import com.valxel.worker.events.EventHandler;
import com.valxel.worker.events.InvalidEventException;
import com.valxel.worker.events.Position;
import java.util.Locale;
import java.util.TreeSet;
import java.util.regex.Pattern;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Component;
import tools.jackson.databind.JsonNode;

/**
 * valxel.ledger.account.opened.v1: {id, book, currency, normal (debit or credit), allow_negative, name,
 * aliases}. An account's book, currency and normal side never change: opening it again with the same id
 * changes only its name and aliases (what people and agents call it), so a replay is harmless and a
 * rename is the same event again.
 */
@Component
public class AccountOpenedHandler implements EventHandler {

    public static final String TYPE = "valxel.ledger.account.opened.v1";
    static final Pattern ID = Pattern.compile("[A-Za-z0-9][A-Za-z0-9._:-]{0,127}");
    private static final Pattern CURRENCY = Pattern.compile("[A-Z]{3}");
    static final int MAX_NAME = 200;
    static final int MAX_ALIASES = 20;

    private final JdbcClient jdbc;

    public AccountOpenedHandler(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    @Override
    public String type() {
        return TYPE;
    }

    @Override
    public void apply(Event event, Position at) {
        String id = id(event, "id");
        String currency = event.dataText("currency");
        if (!CURRENCY.matcher(currency).matches()) {
            throw new InvalidEventException(TYPE + " needs data.currency as an ISO 4217 code");
        }
        jdbc.sql("""
                        insert into ledger_accounts (id, book, currency, normal, allow_negative, name, aliases)
                        values (:id, :book, :currency, :normal, :allowNegative, :name, :aliases)
                        on conflict (id) do update set name = excluded.name, aliases = excluded.aliases""")
                .param("id", id)
                .param("book", id(event, "book"))
                .param("currency", currency)
                .param("normal", side(event.dataText("normal"), TYPE + " needs data.normal: debit or credit").name())
                .param("allowNegative", event.data().path("allow_negative").asBoolean(false))
                .param("name", text(event, "name", MAX_NAME))
                .param("aliases", aliases(event))
                .update();
    }

    /** An optional short text field: absent or null is null; anything else must be a string within max. */
    static String text(Event event, String field, int max) {
        JsonNode v = event.data().path(field);
        if (v.isMissingNode() || v.isNull()) {
            return null;
        }
        if (!v.isString() || v.asString().isBlank() || v.asString().length() > max
                || v.asString().chars().anyMatch(Character::isISOControl)) {
            throw new InvalidEventException(event.type() + " needs data." + field + " as text of at most " + max + " characters");
        }
        return v.asString().strip();
    }

    static String[] aliases(Event event) {
        JsonNode v = event.data().path("aliases");
        if (v.isMissingNode() || v.isNull()) {
            return new String[0];
        }
        if (!v.isArray() || v.size() > MAX_ALIASES) {
            throw new InvalidEventException(TYPE + " needs data.aliases as up to " + MAX_ALIASES + " names");
        }
        TreeSet<String> out = new TreeSet<>();
        for (JsonNode a : v) {
            if (!a.isString() || a.asString().isBlank() || a.asString().length() > 100
                    || a.asString().chars().anyMatch(Character::isISOControl)) {
                throw new InvalidEventException(TYPE + " needs each alias as text of at most 100 characters");
            }
            out.add(a.asString().strip().toLowerCase(Locale.ROOT));
        }
        return out.toArray(String[]::new);
    }

    static String id(Event event, String field) {
        String v = event.dataText(field);
        if (!ID.matcher(v).matches()) {
            throw new InvalidEventException(event.type() + " needs data." + field + " as an id");
        }
        return v;
    }

    static Posting.Side side(String value, String error) {
        return switch (value) {
            case "debit" -> Posting.Side.DEBIT;
            case "credit" -> Posting.Side.CREDIT;
            default -> throw new InvalidEventException(error);
        };
    }
}
