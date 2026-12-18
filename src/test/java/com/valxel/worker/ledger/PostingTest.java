package com.valxel.worker.ledger;

import static com.valxel.worker.ledger.Posting.Side.CREDIT;
import static com.valxel.worker.ledger.Posting.Side.DEBIT;
import static org.assertj.core.api.Assertions.assertThat;

import com.valxel.worker.ledger.Posting.Account;
import com.valxel.worker.ledger.Posting.Entry;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

class PostingTest {

    // A customer's wallet (credit-normal, may not go negative) and the platform's cash (debit-normal).
    static final Account CASH = new Account("cash", "b1", "USD", DEBIT, true, 0);
    static final Account WALLET = new Account("wallet", "b1", "USD", CREDIT, false, -500); // 5.00 available
    static final Account FEES = new Account("fees", "b1", "USD", CREDIT, true, 0);
    static final Map<String, Account> ACCOUNTS = Map.of("cash", CASH, "wallet", WALLET, "fees", FEES);

    static Entry debit(String a, long n) {
        return new Entry(a, DEBIT, n);
    }

    static Entry credit(String a, long n) {
        return new Entry(a, CREDIT, n);
    }

    @Test
    void aBalancedTransferPostsAndMovesBalances() {
        var r = Posting.post("b1", List.of(debit("cash", 1000), credit("wallet", 1000)), ACCOUNTS, null);
        assertThat(r.posted()).isTrue();
        assertThat(r.balances()).containsExactlyInAnyOrderEntriesOf(Map.of("cash", 1000L, "wallet", -1500L));
    }

    @Test
    void severalEntriesMayHitOneAccount() {
        var r = Posting.post("b1", List.of(debit("wallet", 300), credit("cash", 250), credit("fees", 50)), ACCOUNTS, null);
        assertThat(r.balances()).containsEntry("wallet", -200L).containsEntry("fees", -50L);
    }

    @Test
    void theRulesRejectWithAReason() {
        assertThat(Posting.post("b1", List.of(debit("cash", 10), credit("wallet", 9)), ACCOUNTS, null).rejected())
                .isEqualTo("unbalanced");
        assertThat(Posting.post("b1", List.of(debit("cash", 10), debit("fees", 10)), ACCOUNTS, null).rejected())
                .isEqualTo("one_sided");
        assertThat(Posting.post("b1", List.of(debit("cash", 10), credit("nope", 10)), ACCOUNTS, null).rejected())
                .isEqualTo("unknown_account");
        assertThat(Posting.post("b2", List.of(debit("cash", 10), credit("wallet", 10)), ACCOUNTS, null).rejected())
                .isEqualTo("other_book");
        var eur = Map.of("cash", CASH, "eur", new Account("eur", "b1", "EUR", CREDIT, true, 0));
        assertThat(Posting.post("b1", List.of(debit("cash", 10), credit("eur", 10)), eur, null).rejected())
                .isEqualTo("mixed_currency");
        assertThat(Posting.post("b1", List.of(debit("cash", Long.MAX_VALUE), debit("cash", 1), credit("fees", 1)),
                ACCOUNTS, null).rejected()).isEqualTo("too_large");
    }

    @Test
    void aWalletCantGoBelowZeroButMayStillBeTopped() {
        assertThat(Posting.post("b1", List.of(debit("wallet", 501), credit("cash", 501)), ACCOUNTS, null).rejected())
                .isEqualTo("insufficient_funds");
        assertThat(Posting.post("b1", List.of(debit("wallet", 500), credit("cash", 500)), ACCOUNTS, null).posted()).isTrue();
        var overdrawn = Map.of("cash", CASH, "wallet", new Account("wallet", "b1", "USD", CREDIT, false, 200)); // -2.00
        assertThat(Posting.post("b1", List.of(debit("cash", 100), credit("wallet", 100)), overdrawn, null).posted()).isTrue();
    }

    @Test
    void aReversalMirrorsTheOriginalExactly() {
        List<Entry> original = List.of(debit("cash", 1000), credit("wallet", 1000));
        assertThat(Posting.post("b1", List.of(credit("cash", 1000), debit("wallet", 1000)),
                Map.of("cash", CASH, "wallet", WALLET.withBalance(-1500)), original).posted()).isTrue();
        assertThat(Posting.post("b1", List.of(credit("cash", 900), debit("wallet", 900)), ACCOUNTS, original).rejected())
                .isEqualTo("not_a_reversal");
    }
}
