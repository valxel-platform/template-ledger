package com.valxel.worker.ledger;

import com.valxel.worker.audit.Actor;
import com.valxel.worker.audit.Auditor;
import com.valxel.worker.events.Event;
import com.valxel.worker.events.EventHandler;
import com.valxel.worker.events.InvalidEventException;
import com.valxel.worker.events.Position;
import com.valxel.worker.flags.Flags;
import com.valxel.worker.outcomes.ProductEvents;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.TreeSet;
import java.util.function.Function;
import java.util.stream.Collectors;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Component;
import tools.jackson.databind.JsonNode;

/**
 * valxel.ledger.transfer.requested.v1: {id, book, requested_by, entries: [{account, side, amount}],
 * reverses, memo, draft}. {@code memo} is what it's for, in the requester's words; {@code draft} the id of
 * what proposed it (an agent's draft the person confirmed, a form). Both are kept with the transfer and
 * shown in statements, never in logs or the audit trail (the draft's id is audited). Amounts are whole minor units (cents), as integers. Every transfer ends as one row in
 * ledger_transfers, posted or rejected with a reason; a posted one adds its entries and moves the
 * balances, in the same transaction as the event's record (so once, and never half).
 *
 * <p>Producers key the event by its book: one book's transfers are then applied in order, one at a
 * time, which is what makes the balance checks right. A transfer that breaks the contract (a missing
 * field, an amount that isn't a positive integer) goes to the dead-letter topic; one that breaks a rule
 * (unbalanced, insufficient funds) is recorded as rejected, for the requester to read.
 *
 * <p>Posting is behind the product's flag {@code <product>.ledger.posting}, for the person requesting:
 * off, transfers are rejected (flag_off), never half-done. Each outcome is audited (ids only) and
 * counted as a product event.
 */
@Component
public class TransferRequestedHandler implements EventHandler {

    public static final String TYPE = "valxel.ledger.transfer.requested.v1";
    static final int MAX_ENTRIES = 100;
    static final int MAX_MEMO = 500;

    private final JdbcClient jdbc;
    private final Flags flags;
    private final Auditor auditor;
    private final Actor self;

    public TransferRequestedHandler(JdbcClient jdbc, Flags flags, Auditor auditor,
            @Value("${spring.application.name}") String service) {
        this.jdbc = jdbc;
        this.flags = flags;
        this.auditor = auditor;
        this.self = Actor.service(service);
    }

    public static String postingFlag(String product) {
        return product + ".ledger.posting";
    }

    @Override
    public String type() {
        return TYPE;
    }

    @Override
    public void apply(Event event, Position at) {
        String id = AccountOpenedHandler.id(event, "id");
        String book = AccountOpenedHandler.id(event, "book");
        String requestedBy = event.dataText("requested_by");
        List<Posting.Entry> entries = entries(event.data().path("entries"));
        String reverses = event.data().path("reverses").isString() ? AccountOpenedHandler.id(event, "reverses") : null;
        String memo = AccountOpenedHandler.text(event, "memo", MAX_MEMO);
        String draft = event.data().path("draft").isString() ? AccountOpenedHandler.id(event, "draft") : null;
        if (jdbc.sql("select 1 from ledger_transfers where id = :id").param("id", id).query(Integer.class).optional().isPresent()) {
            return; // already decided: the same transfer requested again
        }
        String product = event.source() == null ? "" : event.source().split("/", 2)[0];
        Posting.Result result = flags.enabled(postingFlag(product.isBlank() ? "example" : product), requestedBy)
                ? post(book, entries, reverses)
                : new Posting.Result("flag_off", Map.of());
        jdbc.sql("""
                        insert into ledger_transfers (id, book, status, reason, reverses, requested_by, memo, draft,
                            source_partition, source_offset)
                        values (:id, :book, :status, :reason, :reverses, :requestedBy, :memo, :draft, :partition, :offset)""")
                .param("id", id).param("book", book)
                .param("status", result.posted() ? "posted" : "rejected").param("reason", result.rejected())
                .param("reverses", result.posted() ? reverses : null).param("requestedBy", requestedBy)
                .param("memo", memo).param("draft", draft)
                .param("partition", at.partition()).param("offset", at.offset())
                .update();
        if (result.posted()) {
            for (int i = 0; i < entries.size(); i++) {
                Posting.Entry e = entries.get(i);
                jdbc.sql("insert into ledger_entries (transfer_id, seq, account_id, side, amount) values (:t, :s, :a, :side, :amount)")
                        .param("t", id).param("s", i).param("a", e.account()).param("side", e.side().name())
                        .param("amount", e.amount()).update();
            }
            result.balances().forEach((account, balance) -> jdbc
                    .sql("update ledger_accounts set balance = :b where id = :id").param("b", balance).param("id", account).update());
        }
        auditor.record("ledger.transfer.post", self, "transfer", List.of(id), result.posted() ? "success" : "denied",
                result.posted() ? "" : result.rejected(), requestedBy, draft == null
                        ? Map.of("book", book, "entries", entries.size())
                        : Map.of("book", book, "entries", entries.size(), "draft", draft));
        if (result.posted()) {
            ProductEvents.record("transfer_posted", Map.of());
        } else {
            ProductEvents.record("transfer_rejected", Map.of("reason", result.rejected()));
        }
    }

    private Posting.Result post(String book, List<Posting.Entry> entries, String reverses) {
        // Lock the accounts in id order: two books never wait on each other in different orders.
        List<String> ids = new ArrayList<>(new TreeSet<>(entries.stream().map(Posting.Entry::account).toList()));
        Map<String, Posting.Account> accounts = jdbc.sql("""
                        select id, book, currency, normal, allow_negative, balance from ledger_accounts
                        where id in (:ids) order by id for update""")
                .param("ids", ids)
                .query((rs, n) -> new Posting.Account(rs.getString("id"), rs.getString("book"), rs.getString("currency"),
                        Posting.Side.valueOf(rs.getString("normal")), rs.getBoolean("allow_negative"), rs.getLong("balance")))
                .list().stream().collect(Collectors.toMap(Posting.Account::id, Function.identity()));
        List<Posting.Entry> original = null;
        if (reverses != null) {
            var status = jdbc.sql("""
                            select status, (select count(*) from ledger_transfers r where r.reverses = t.id) as reversed
                            from ledger_transfers t where id = :id""")
                    .param("id", reverses).query().listOfRows();
            if (status.isEmpty() || !"posted".equals(status.get(0).get("status"))) {
                return new Posting.Result("nothing_to_reverse", Map.of());
            }
            if (((Number) status.get(0).get("reversed")).longValue() > 0) {
                return new Posting.Result("already_reversed", Map.of());
            }
            original = jdbc.sql("select account_id, side, amount from ledger_entries where transfer_id = :id")
                    .param("id", reverses)
                    .query((rs, n) -> new Posting.Entry(rs.getString(1), Posting.Side.valueOf(rs.getString(2)), rs.getLong(3)))
                    .list();
        }
        return Posting.post(book, entries, accounts, original);
    }

    static List<Posting.Entry> entries(JsonNode node) {
        if (!node.isArray() || node.size() < 2 || node.size() > MAX_ENTRIES) {
            throw new InvalidEventException(TYPE + " needs data.entries: 2 to " + MAX_ENTRIES + " entries");
        }
        List<Posting.Entry> out = new ArrayList<>();
        for (JsonNode e : node) {
            JsonNode account = e.path("account");
            JsonNode amount = e.path("amount");
            if (!account.isString() || !AccountOpenedHandler.ID.matcher(account.asString()).matches()) {
                throw new InvalidEventException(TYPE + " needs each entry's account as an id");
            }
            if (!amount.isIntegralNumber() || !amount.canConvertToLong() || amount.asLong() <= 0) {
                throw new InvalidEventException(TYPE + " needs each entry's amount as a positive whole number of minor units");
            }
            String side = e.path("side").isString() ? e.path("side").asString() : "";
            out.add(new Posting.Entry(account.asString(),
                    AccountOpenedHandler.side(side, TYPE + " needs each entry's side: debit or credit"), amount.asLong()));
        }
        return out;
    }
}
