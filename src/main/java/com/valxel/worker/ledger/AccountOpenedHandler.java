package com.valxel.worker.ledger;

import com.valxel.worker.events.Event;
import com.valxel.worker.events.EventHandler;
import com.valxel.worker.events.InvalidEventException;
import com.valxel.worker.events.Position;
import java.util.regex.Pattern;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Component;

/**
 * valxel.ledger.account.opened.v1: {id, book, currency, normal (debit or credit), allow_negative}. An
 * account's book, currency and normal side never change: opening it again with the same id changes
 * nothing, so a replay is harmless.
 */
@Component
public class AccountOpenedHandler implements EventHandler {

    public static final String TYPE = "valxel.ledger.account.opened.v1";
    static final Pattern ID = Pattern.compile("[A-Za-z0-9][A-Za-z0-9._:-]{0,127}");
    private static final Pattern CURRENCY = Pattern.compile("[A-Z]{3}");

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
                        insert into ledger_accounts (id, book, currency, normal, allow_negative)
                        values (:id, :book, :currency, :normal, :allowNegative)
                        on conflict (id) do nothing""")
                .param("id", id)
                .param("book", id(event, "book"))
                .param("currency", currency)
                .param("normal", side(event.dataText("normal"), TYPE + " needs data.normal: debit or credit").name())
                .param("allowNegative", event.data().path("allow_negative").asBoolean(false))
                .update();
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
