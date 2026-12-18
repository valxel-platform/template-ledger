package com.valxel.worker.ledger;

import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;

/**
 * The ledger's rules, without the database: whether a transfer may post, and the balances it leaves.
 *
 * <p>Balances are signed, debits positive and credits negative. An account's <em>available</em> balance
 * is in its normal direction: the balance for a debit-normal account (cash, receivables), minus it for
 * a credit-normal one (a customer's wallet, revenue). An account that doesn't allow negative may not
 * go below zero available.
 */
public final class Posting {

    public enum Side { DEBIT, CREDIT }

    public record Entry(String account, Side side, long amount) {}

    public record Account(String id, String book, String currency, Side normal, boolean allowNegative, long balance) {
        long available(long signed) {
            return normal == Side.DEBIT ? signed : -signed;
        }

        Account withBalance(long newBalance) {
            return new Account(id, book, currency, normal, allowNegative, newBalance);
        }
    }

    /** Posted, with each touched account's new balance; or rejected, with why (a reason code, no data). */
    public record Result(String rejected, Map<String, Long> balances) {
        public boolean posted() {
            return rejected == null;
        }

        static Result reject(String reason) {
            return new Result(reason, Map.of());
        }
    }

    private Posting() {}

    /**
     * @param accounts the accounts the entries name that exist, by id
     * @param reverses the entries of the transfer this one reverses, or null; it must mirror them exactly
     */
    public static Result post(String book, List<Entry> entries, Map<String, Account> accounts, List<Entry> reverses) {
        long debits = 0;
        long credits = 0;
        String currency = null;
        Map<String, Long> balances = new LinkedHashMap<>();
        for (Entry e : entries) {
            Account a = accounts.get(e.account());
            if (a == null) {
                return Result.reject("unknown_account");
            }
            if (!a.book().equals(book)) {
                return Result.reject("other_book");
            }
            if (currency != null && !currency.equals(a.currency())) {
                return Result.reject("mixed_currency");
            }
            currency = a.currency();
            try {
                if (e.side() == Side.DEBIT) {
                    debits = Math.addExact(debits, e.amount());
                } else {
                    credits = Math.addExact(credits, e.amount());
                }
                long signed = e.side() == Side.DEBIT ? e.amount() : -e.amount();
                balances.merge(a.id(), Math.addExact(a.balance(), signed), (old, ignored) -> Math.addExact(old, signed));
            } catch (ArithmeticException overflow) {
                return Result.reject("too_large");
            }
        }
        if (debits == 0 || credits == 0) {
            return Result.reject("one_sided");
        }
        if (debits != credits) {
            return Result.reject("unbalanced");
        }
        if (reverses != null && !mirrors(entries, reverses)) {
            return Result.reject("not_a_reversal");
        }
        for (var b : balances.entrySet()) {
            Account a = accounts.get(b.getKey());
            long after = a.available(b.getValue());
            // Only a transfer that lowers an account below zero is refused: one that adds to it never is.
            if (!a.allowNegative() && after < 0 && after < a.available(a.balance())) {
                return Result.reject("insufficient_funds");
            }
        }
        return new Result(null, balances);
    }

    /** The same accounts and amounts, each on the other side. */
    static boolean mirrors(List<Entry> entries, List<Entry> original) {
        return Objects.equals(count(entries, true), count(original, false));
    }

    private static Map<Entry, Integer> count(List<Entry> entries, boolean flip) {
        Map<Entry, Integer> out = new HashMap<>();
        for (Entry e : entries) {
            Side side = flip ? (e.side() == Side.DEBIT ? Side.CREDIT : Side.DEBIT) : e.side();
            out.merge(new Entry(e.account(), side, e.amount()), 1, Integer::sum);
        }
        return out;
    }
}
