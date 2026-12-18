package com.valxel.worker.ledger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.valxel.worker.audit.Actor;
import com.valxel.worker.audit.Auditor;
import com.valxel.worker.events.Event;
import com.valxel.worker.events.InvalidEventException;
import com.valxel.worker.events.Position;
import com.valxel.worker.flags.Flags;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.testcontainers.service.connection.ServiceConnection;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.kafka.KafkaContainer;
import org.testcontainers.postgresql.PostgreSQLContainer;
import tools.jackson.databind.ObjectMapper;

/** Accounts, transfers and reversals against real Postgres (Testcontainers; needs Docker). */
@SpringBootTest
@Testcontainers
class LedgerIntegrationTest {

    @Container
    @ServiceConnection
    static final PostgreSQLContainer postgres = new PostgreSQLContainer("postgres:16-alpine");

    @Container
    @ServiceConnection
    static final KafkaContainer kafka = new KafkaContainer("apache/kafka:4.1.0");

    static final Actor SELF = Actor.service("template-ledger");

    @Autowired JdbcClient jdbc;
    @Autowired ObjectMapper mapper;
    @Autowired AccountOpenedHandler accounts;
    @Autowired TransferRequestedHandler transfers;
    @MockitoBean Flags flags;
    @MockitoBean Auditor auditor;

    private long offset;

    @BeforeEach
    void clean() {
        jdbc.sql("truncate ledger_entries, ledger_transfers, ledger_accounts, applied_events").update();
        when(flags.enabled(anyString(), anyString())).thenReturn(true);
        open("cash", "debit", true);
        open("wallet", "credit", false);
    }

    private Event event(String type, String data) {
        return Event.parse("""
                {"specversion":"1.0","id":"e-%d","source":"shop/payments-api","type":"%s","data":%s}"""
                .formatted(++offset, type, data), mapper);
    }

    private void open(String id, String normal, boolean allowNegative) {
        accounts.apply(event(AccountOpenedHandler.TYPE, """
                {"id":"%s","book":"b1","currency":"USD","normal":"%s","allow_negative":%s}"""
                .formatted(id, normal, allowNegative)), new Position("t", 0, ++offset));
    }

    private void transfer(String id, String entries, String extra) {
        transfers.apply(event(TransferRequestedHandler.TYPE, """
                {"id":"%s","book":"b1","requested_by":"u-1","entries":%s%s}""".formatted(id, entries, extra)),
                new Position("t", 0, ++offset));
    }

    private static String move(String from, String to, long amount) {
        return """
                [{"account":"%s","side":"debit","amount":%d},{"account":"%s","side":"credit","amount":%d}]"""
                .formatted(from, amount, to, amount);
    }

    private Map<String, Object> outcome(String id) {
        return jdbc.sql("select status, reason from ledger_transfers where id = :id").param("id", id).query().singleRow();
    }

    private long available(String account) {
        return jdbc.sql("select available from ledger_balances where account_id = :a").param("a", account)
                .query(Long.class).single();
    }

    @Test
    void aTopUpPostsOnceAndTheBalancesAgreeWithTheEntries() {
        transfer("t-1", move("cash", "wallet", 1000), "");
        transfer("t-1", move("cash", "wallet", 1000), ""); // requested again: decided already
        assertThat(outcome("t-1")).containsEntry("status", "posted");
        assertThat(available("wallet")).isEqualTo(1000);
        assertThat(available("cash")).isEqualTo(1000);
        assertThat(jdbc.sql("select count(*) from ledger_entries").query(Long.class).single()).isEqualTo(2);
        assertThat(jdbc.sql("select count(*) from ledger_balance_check").query(Long.class).single()).isZero();
        verify(auditor).record("ledger.transfer.post", SELF, "transfer", List.of("t-1"), "success", "", "u-1",
                Map.of("book", "b1", "entries", 2));
        verify(flags).enabled("shop.ledger.posting", "u-1");
    }

    @Test
    void aWalletCantBeOverdrawnAndTheRejectionIsRecorded() {
        transfer("t-1", move("wallet", "cash", 1), "");
        assertThat(outcome("t-1")).containsEntry("status", "rejected").containsEntry("reason", "insufficient_funds");
        assertThat(available("wallet")).isZero();
        assertThat(jdbc.sql("select count(*) from ledger_entries").query(Long.class).single()).isZero();
        verify(auditor).record("ledger.transfer.post", SELF, "transfer", List.of("t-1"), "denied", "insufficient_funds",
                "u-1", Map.of("book", "b1", "entries", 2));
    }

    @Test
    void withPostingOffEveryTransferIsRejected() {
        when(flags.enabled("shop.ledger.posting", "u-1")).thenReturn(false);
        transfer("t-1", move("cash", "wallet", 1000), "");
        assertThat(outcome("t-1")).containsEntry("reason", "flag_off");
        assertThat(available("wallet")).isZero();
    }

    @Test
    void aReversalUndoesATransferOnce() {
        transfer("t-1", move("cash", "wallet", 1000), "");
        transfer("t-2", move("wallet", "cash", 1000), ",\"reverses\":\"t-1\"");
        transfer("t-3", move("wallet", "cash", 1000), ",\"reverses\":\"t-1\"");
        transfer("t-4", move("wallet", "cash", 5), ",\"reverses\":\"t-404\"");
        assertThat(outcome("t-2")).containsEntry("status", "posted");
        assertThat(outcome("t-3")).containsEntry("reason", "already_reversed");
        assertThat(outcome("t-4")).containsEntry("reason", "nothing_to_reverse");
        assertThat(available("wallet")).isZero();
        assertThat(jdbc.sql("select reverses from ledger_statement where transfer_id = 't-2' limit 1")
                .query(String.class).single()).isEqualTo("t-1");
    }

    @Test
    void theLedgerIsAppendOnly() {
        transfer("t-1", move("cash", "wallet", 1000), "");
        assertThatThrownBy(() -> jdbc.sql("update ledger_entries set amount = 1").update())
                .hasMessageContaining("append-only");
        assertThatThrownBy(() -> jdbc.sql("delete from ledger_transfers").update()).hasMessageContaining("append-only");
    }

    @Test
    void anAccountOpensOnceAndKeepsItsTerms() {
        accounts.apply(event(AccountOpenedHandler.TYPE,
                "{\"id\":\"wallet\",\"book\":\"b9\",\"currency\":\"EUR\",\"normal\":\"debit\"}"), new Position("t", 0, 99));
        assertThat(jdbc.sql("select book from ledger_accounts where id = 'wallet'").query(String.class).single())
                .isEqualTo("b1");
    }

    @Test
    void peopleAndAgentsFindAnAccountByWhatTheyCallIt() {
        accounts.apply(event(AccountOpenedHandler.TYPE, """
                {"id":"ops","book":"b1","currency":"USD","normal":"credit","name":"Ops wallet",
                 "aliases":["Operating account","ops"," OPS "]}"""), new Position("t", 0, ++offset));
        assertThat(jdbc.sql("select account_id from ledger_balances where :a = any(aliases)")
                .param("a", "operating account").query(String.class).single()).isEqualTo("ops");
        // Opening it again renames it; its terms stay.
        accounts.apply(event(AccountOpenedHandler.TYPE, """
                {"id":"ops","book":"b9","currency":"EUR","normal":"debit","name":"Operations"}"""), new Position("t", 0, ++offset));
        Map<String, Object> row = jdbc.sql("select book, currency, name, cardinality(aliases) as n from ledger_balances where account_id = 'ops'")
                .query().singleRow();
        assertThat(row).containsEntry("book", "b1").containsEntry("currency", "USD").containsEntry("name", "Operations")
                .containsEntry("n", 0);
    }

    @Test
    void aTransferKeepsWhatItWasForAndWhatProposedIt() {
        transfer("t-1", move("cash", "wallet", 1000), ",\"memo\":\"March contractors\",\"draft\":\"draft-7\"");
        transfer("t-2", move("wallet", "cash", 5000), ",\"memo\":\"Too much\""); // rejected: kept with its memo too
        assertThat(jdbc.sql("select memo, draft, requested_by from ledger_statement where transfer_id = 't-1' and seq = 0")
                .query().singleRow()).containsEntry("memo", "March contractors").containsEntry("draft", "draft-7")
                .containsEntry("requested_by", "u-1");
        assertThat(jdbc.sql("select memo from ledger_transfers where id = 't-2'").query(String.class).single())
                .isEqualTo("Too much");
    }

    @Test
    void aBrokenContractGoesToDeadLetters() {
        assertThatThrownBy(() -> transfer("t-1", "[{\"account\":\"cash\",\"side\":\"debit\",\"amount\":10}]", ""))
                .isInstanceOf(InvalidEventException.class);
        assertThatThrownBy(() -> transfer("t-1", move("cash", "wallet", -5), "")).isInstanceOf(InvalidEventException.class);
        assertThatThrownBy(() -> transfer("t-1", move("cash", "wallet", 0), ""))
                .isInstanceOf(InvalidEventException.class);
        assertThatThrownBy(() -> transfer("t-1",
                "[{\"account\":\"cash\",\"side\":\"debit\",\"amount\":1.5},{\"account\":\"wallet\",\"side\":\"credit\",\"amount\":1.5}]",
                "")).isInstanceOf(InvalidEventException.class);
        assertThatThrownBy(() -> transfer("t-1",
                "[{\"account\":\"cash\",\"side\":\"up\",\"amount\":1},{\"account\":\"wallet\",\"side\":\"credit\",\"amount\":1}]",
                "")).isInstanceOf(InvalidEventException.class);
        assertThatThrownBy(() -> open("bad id", "debit", true)).isInstanceOf(InvalidEventException.class);
        assertThatThrownBy(() -> accounts.apply(event(AccountOpenedHandler.TYPE,
                "{\"id\":\"x\",\"book\":\"b1\",\"currency\":\"usd\",\"normal\":\"debit\"}"), new Position("t", 0, 1)))
                .isInstanceOf(InvalidEventException.class);
        assertThatThrownBy(() -> transfer("t-1", move("cash", "wallet", 1), ",\"memo\":\"" + "x".repeat(501) + "\""))
                .isInstanceOf(InvalidEventException.class);
        assertThatThrownBy(() -> transfer("t-1", move("cash", "wallet", 1), ",\"memo\":7")).isInstanceOf(InvalidEventException.class);
        assertThatThrownBy(() -> transfer("t-1", move("cash", "wallet", 1), ",\"draft\":\"no spaces\""))
                .isInstanceOf(InvalidEventException.class);
        assertThatThrownBy(() -> accounts.apply(event(AccountOpenedHandler.TYPE,
                "{\"id\":\"x\",\"book\":\"b1\",\"currency\":\"USD\",\"normal\":\"debit\",\"aliases\":[1]}"),
                new Position("t", 0, 1))).isInstanceOf(InvalidEventException.class);
        assertThat(jdbc.sql("select count(*) from ledger_transfers").query(Long.class).single()).isZero();
    }
}
