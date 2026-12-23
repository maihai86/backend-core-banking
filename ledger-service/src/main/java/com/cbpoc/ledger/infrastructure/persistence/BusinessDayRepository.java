package com.cbpoc.ledger.infrastructure.persistence;

import com.cbpoc.ledger.domain.ValueDateMovement;
import org.jooq.DSLContext;
import org.springframework.stereotype.Repository;

import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;

/** Cut-off, EOD self-check (01) and snapshots. Plain SQL: these are set queries over the whole ledger. */
@Repository
public class BusinessDayRepository {

    /** Enough to investigate; a broken ledger could otherwise return millions of rows. */
    private static final int MAX_PROBLEMS = 20;

    private final DSLContext dsl;

    public BusinessDayRepository(DSLContext dsl) {
        this.dsl = dsl;
    }

    /** Waits for every running post(); new ones queue behind it. Released at commit/rollback. */
    public void enterExclusive() {
        dsl.fetch("select pg_advisory_xact_lock(?)", DayGate.DAY_GATE_KEY);
    }

    public Optional<String> status(LocalDate day) {
        return dsl.resultQuery("select status from business_days where business_date = ?", day)
                .fetchOptional(0, String.class);
    }

    public boolean move(LocalDate day, String from, String to) {
        return dsl.execute("update business_days set status = ? where business_date = ? and status = ?", to, day, from) == 1;
    }

    public void open(LocalDate day) {
        dsl.execute("insert into business_days (business_date, status) values (?, 'OPEN')", day);
    }

    public LocalDate dayAfter(LocalDate day) {
        return dsl.resultQuery("select min(business_date) from business_days where business_date > ?", day)
                .fetchSingle(0, LocalDate.class);
    }

    public Optional<LocalDate> firstUnclosedBefore(LocalDate day) {
        return dsl.resultQuery("select business_date from business_days where business_date < ? and status <> 'CLOSED' "
                + "order by business_date limit 1", day).fetchOptional(0, LocalDate.class);
    }

    /**
     * Balances keep moving with the postings of later days, so check 3 subtracts those. Balances and postings must come
     * from the same snapshot: check 3 is one statement, and the caller's REPEATABLE READ keeps that true if it is split.
     */
    public List<String> selfCheck(LocalDate day) {
        var problems = new ArrayList<String>();
        problems.addAll(dsl.resultQuery("""
                select 'sum DR - sum CR = ' || sum(case side when 'DR' then amount else -amount end) || ' ' || currency
                from postings where booking_date = ?
                group by currency having sum(case side when 'DR' then amount else -amount end) <> 0
                """, day).fetch(0, String.class));
        problems.addAll(dsl.resultQuery("""
                select 'entry ' || e.id || ' is not balanced, has fewer than 2 postings or a posting on another day'
                from journal_entries e left join postings p on p.entry_id = e.id
                where e.booking_date = ?
                group by e.id
                having count(p.id) < 2 or bool_or(p.booking_date <> e.booking_date) or exists (
                  select 1 from postings x where x.entry_id = e.id group by x.currency
                  having sum(case x.side when 'DR' then x.amount else -x.amount end) <> 0)
                order by e.id limit ?
                """, day, MAX_PROBLEMS).fetch(0, String.class));
        problems.addAll(dsl.resultQuery("""
                with moved as (
                  select p.ledger_account_id as id,
                         sum(case when p.side = a.normal_side then p.amount else -p.amount end)
                           filter (where p.booking_date = ?) as today,
                         sum(case when p.side = a.normal_side then p.amount else -p.amount end)
                           filter (where p.booking_date > ?) as later
                  from postings p join ledger_accounts a on a.id = p.ledger_account_id
                  where p.booking_date >= ?
                  group by p.ledger_account_id
                ), projected as (
                  select ledger_account_id as id, sum(booked) as booked, sum(available) as available
                  from balances group by ledger_account_id
                ), held as (
                  select ledger_account_id as id, sum(amount) as amount from holds where status = 'ACTIVE'
                  group by ledger_account_id
                )
                select a.code || ': balances say ' || (coalesce(b.booked, 0) - coalesce(m.later, 0)) || ' (available '
                       || (coalesce(b.available, 0) - coalesce(m.later, 0)) || '), the journal says '
                       || (coalesce(s.booked, 0) + coalesce(m.today, 0))
                from ledger_accounts a
                left join projected b on b.id = a.id
                left join moved m on m.id = a.id
                left join held h on h.id = a.id
                left join balance_snapshots s on s.ledger_account_id = a.id
                     and s.as_of_date = (select max(business_date) from business_days where business_date < ?)
                where coalesce(b.booked, 0) - coalesce(m.later, 0) <> coalesce(s.booked, 0) + coalesce(m.today, 0)
                   or coalesce(b.available, 0) <> coalesce(b.booked, 0) - coalesce(h.amount, 0)
                order by a.code limit ?
                """, day, day, day, day, MAX_PROBLEMS).fetch(0, String.class));
        return problems;
    }

    /** snapshot(D) = snapshot(previous day) + postings of D, i.e. from the journal and not from the projection. */
    public void writeSnapshots(LocalDate day) {
        dsl.execute("""
                insert into balance_snapshots (ledger_account_id, as_of_date, booked)
                select a.id, ?, coalesce(s.booked, 0) + coalesce(
                         (select sum(case when p.side = a.normal_side then p.amount else -p.amount end)
                          from postings p where p.ledger_account_id = a.id and p.booking_date = ?), 0)
                from ledger_accounts a
                left join balance_snapshots s on s.ledger_account_id = a.id
                     and s.as_of_date = (select max(business_date) from business_days where business_date < ?)
                """, day, day, day);
    }

    public List<ValueDateMovement> movements(LocalDate day, String accountPrefix, String afterCode,
                                             LocalDate afterValueDate, int limit) {
        return dsl.resultQuery("""
                select a.code, e.value_date, sum(case when p.side = a.normal_side then p.amount else -p.amount end)
                from postings p
                join journal_entries e on e.id = p.entry_id
                join ledger_accounts a on a.id = p.ledger_account_id
                where p.booking_date = ? and starts_with(a.code, ?) and (a.code, e.value_date) > (?, ?)
                group by a.code, e.value_date
                order by a.code, e.value_date limit ?
                """, day, accountPrefix, afterCode, afterValueDate, limit)
                .fetch(r -> new ValueDateMovement(r.get(0, String.class), r.get(1, LocalDate.class),
                        r.get(2, java.math.BigDecimal.class).longValueExact()));
    }
}
