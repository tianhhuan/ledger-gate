package io.ledger.core.internal;

import io.ledger.core.command.EntryCommand;
import io.ledger.core.command.PostTxCommand;
import io.ledger.core.command.ReverseTxCommand;
import io.ledger.core.command.TransactionQuery;
import io.ledger.core.model.*;
import io.ledger.core.service.LedgerPostingService;
import io.vertx.core.Future;
import io.vertx.core.json.JsonObject;
import io.vertx.sqlclient.Pool;
import io.vertx.sqlclient.SqlClient;
import io.vertx.sqlclient.Tuple;
import java.math.BigInteger;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Function;

import static io.ledger.core.error.LedgerErrorCode.*;
import static io.ledger.core.internal.LedgerSql.*;

final class PostingService implements LedgerPostingService {
    private static final String TX_COLUMNS = """
            ledger_tx.*, (SELECT r.id FROM ledger_tx r WHERE r.reversal_of_tx_id = ledger_tx.id) AS reversed_by_tx_id
            """;
    private final Pool pool;

    PostingService(Pool pool) {
        this.pool = pool;
    }

    @Override
    public Future<Posting> postTransaction(PostTxCommand command) {
        return checked(() -> {
            required(command, "command");
            validateHeader(command.ledgerCode(), command.idempotencyKey(), command.bizType(), command.bizRefId(),
                    command.memo(), command.createdBy());
            TxType type = required(command.txType(), "txType");
            require(type != TxType.REVERSAL && type != TxType.HOLD_SETTLE, "Use the corresponding ledger operation for " + type);
            JsonObject metadata = copyMetadata(command.metadata());
            List<EntryCommand> entries = validateEntries(command.entries());
            String hash = PayloadHash.hash(command.ledgerCode(), command.idempotencyKey(), type, command.bizType(),
                    command.bizRefId(), command.memo(), PayloadHash.metadata(metadata), command.createdBy(), entries);
            var draft = new Draft(command.ledgerCode(), command.idempotencyKey(), type, command.bizType(),
                    command.bizRefId(), null, hash, command.memo(), metadata, command.createdBy(), entries);
            return submit(draft.ledgerCode(), draft.key(), hash, null, conn -> post(conn, draft));
        });
    }

    @Override
    public Future<Posting> reverseTransaction(ReverseTxCommand command) {
        return checked(() -> {
            required(command, "command");
            validateHeader(command.ledgerCode(), command.idempotencyKey(), null, null, command.memo(), command.createdBy());
            positiveId(command.originalTxId());
            JsonObject metadata = copyMetadata(command.metadata());
            String hash = PayloadHash.hash(command.ledgerCode(), command.idempotencyKey(), TxType.REVERSAL,
                    command.originalTxId(), command.memo(), PayloadHash.metadata(metadata), command.createdBy());
            return submit(command.ledgerCode(), command.idempotencyKey(), hash, command.originalTxId(),
                    conn -> find(conn, command.ledgerCode(), command.originalTxId()).compose(original -> {
                        require(original.txType() != TxType.REVERSAL, "A reversal cannot itself be reversed");
                        return details(conn, original).compose(posting -> {
                            // Undo the original sequence so intermediate balances retrace its steps.
                            List<EntryCommand> entries = posting.entries().reversed().stream()
                                    .map(entry -> new EntryCommand(entry.accountId(), entry.assetCode(),
                                            entry.direction().opposite(), entry.amount())).toList();
                            return post(conn, new Draft(command.ledgerCode(), command.idempotencyKey(), TxType.REVERSAL,
                                    original.bizType(), original.bizRefId(), original.id(), hash, command.memo(),
                                    metadata, command.createdBy(), validateEntries(entries)));
                        });
                    }));
        });
    }

    @Override
    public Future<Posting> getTransaction(long txId) {
        return checked(() -> {
            positiveId(txId);
            return pool.withTransaction(conn -> find(conn, null, txId).compose(tx -> details(conn, tx)));
        });
    }

    @Override
    public Future<Posting> getTransaction(String ledgerCode, long txId) {
        return checked(() -> {
            text(ledgerCode, 64, "ledgerCode");
            positiveId(txId);
            return pool.withTransaction(conn -> find(conn, ledgerCode, txId).compose(tx -> details(conn, tx)));
        });
    }

    @Override
    public Future<Page<LedgerTx>> listTransactions(TransactionQuery query) {
        return checked(() -> {
            required(query, "query");
            var filter = new Filter().equal("ledger_code", query.ledgerCode()).equal("tx_type", query.txType())
                    .equal("biz_type", query.bizType()).equal("biz_ref_id", query.bizRefId());
            if (query.postedFrom() != null) filter.where("posted_at >= ?", LocalDateTime.ofInstant(query.postedFrom(), java.time.ZoneOffset.UTC));
            if (query.postedTo() != null) filter.where("posted_at < ?", LocalDateTime.ofInstant(query.postedTo(), java.time.ZoneOffset.UTC));
            return pool.withTransaction(conn -> filter.page(conn, "ledger_tx", TX_COLUMNS, "posted_at DESC, id DESC",
                    query.page(), query.pageSize(), LedgerRows::transaction));
        });
    }

    private Future<Posting> submit(String ledgerCode, String key, String hash, Long reversalOf,
                                   Function<SqlClient, Future<Posting>> operation) {
        return pool.withTransaction(conn -> byKey(conn, ledgerCode, key).compose(existing ->
                existing == null ? operation.apply(conn) : replay(conn, existing, hash)))
                .recover(cause -> {
                    if (!(cause instanceof DuplicateTx)) return Future.failedFuture(cause);
                    // The first transaction's consistent-read snapshot may predate the winning insert.
                    return pool.withTransaction(conn -> byKey(conn, ledgerCode, key).compose(existing -> {
                        if (existing != null) return replay(conn, existing, hash);
                        if (reversalOf == null) return Future.failedFuture(cause.getCause());
                        return first(conn, "SELECT id FROM ledger_tx WHERE reversal_of_tx_id = ?", reversalOf)
                                .compose(reversal -> Future.failedFuture(reversal == null ? cause.getCause()
                                        : error(LEDGER_ALREADY_REVERSED, "Transaction already reversed: " + reversalOf)));
                    }));
                });
    }

    private static Future<Posting> replay(SqlClient conn, LedgerTx existing, String hash) {
        if (!existing.payloadHash().equals(hash)) {
            return Future.failedFuture(error(LEDGER_IDEMPOTENCY_CONFLICT, "Transaction key has a different payload"));
        }
        return details(conn, existing);
    }

    private static Future<Posting> post(SqlClient conn, Draft draft) {
        return Accounts.lock(conn, draft.entries().stream().map(EntryCommand::accountId).toList())
                .compose(locked -> write(conn, draft, locked, null));
    }

    static Future<Posting> write(SqlClient conn, Draft draft, Map<Long, Account> locked, Hold release) {
        LocalDateTime time = now();
        return query(conn, """
                INSERT INTO ledger_tx (ledger_code, idempotency_key, tx_type, biz_type, biz_ref_id,
                    reversal_of_tx_id, payload_hash, memo, metadata_json, created_by, posted_at)
                VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
                """, draft.ledgerCode(), draft.key(), draft.type().name(), draft.bizType(), draft.bizRefId(),
                draft.reversalOf(), draft.hash(), draft.memo(), draft.metadata(), draft.createdBy(), time)
                .recover(cause -> Future.failedFuture(duplicate(cause) ? new DuplicateTx(cause) : cause))
                .compose(inserted -> {
                    long txId = insertedId(inserted);
                    var balances = new LinkedHashMap<Long, Long>();
                    var entries = new ArrayList<Tuple>();
                    for (EntryCommand leg : draft.entries()) {
                        Account account = Accounts.activeAccount(locked, draft.ledgerCode(), leg.accountId(), leg.assetCode());
                        long delta = account.normalSide() == leg.direction() ? leg.amount() : -leg.amount();
                        long balance = add(balances.getOrDefault(account.id(), account.balance()), delta);
                        balances.put(account.id(), balance);
                        entries.add(Tuple.of(txId, draft.ledgerCode(), account.id(), leg.assetCode(),
                                leg.direction().name(), leg.amount(), balance, time));
                    }
                    var updates = new ArrayList<Tuple>();
                    for (var item : balances.entrySet()) {
                        Account account = locked.get(item.getKey());
                        long balance = item.getValue();
                        long frozen = release != null && release.accountId() == account.id()
                                ? Holds.releasedFrozen(account, release) : account.frozen();
                        // Compare directly because subtracting frozen could overflow a negative balance.
                        if (account.overdraftPolicy() == OverdraftPolicy.FORBID && balance < frozen) {
                            throw error(LEDGER_INSUFFICIENT_BALANCE, "Insufficient available balance: " + account.id());
                        }
                        add(account.version(), 1);
                        updates.add(Tuple.of(balance, frozen, time, account.id()));
                    }
                    return conn.preparedQuery("""
                            UPDATE ledger_account SET balance = ?, frozen = ?, updated_at = ?, version = version + 1 WHERE id = ?
                            """).executeBatch(updates)
                            .compose(ignored -> conn.preparedQuery("""
                                    INSERT INTO ledger_entry
                                        (tx_id, ledger_code, account_id, asset_code, direction, amount, balance_after, created_at)
                                    VALUES (?, ?, ?, ?, ?, ?, ?, ?)
                                    """).executeBatch(entries))
                            .compose(ignored -> find(conn, draft.ledgerCode(), txId))
                            .compose(tx -> details(conn, tx));
                });
    }

    static Future<LedgerTx> find(SqlClient conn, String ledgerCode, long txId) {
        String sql = "SELECT " + TX_COLUMNS + " FROM ledger_tx WHERE id = ?";
        var lookup = ledgerCode == null ? first(conn, sql, txId)
                : first(conn, sql + " AND ledger_code = ?", txId, ledgerCode);
        return lookup
                .map(row -> {
                    if (row == null) throw error(LEDGER_TX_NOT_FOUND, "Transaction does not exist in ledger: " + txId);
                    return LedgerRows.transaction(row);
                });
    }

    private static Future<LedgerTx> byKey(SqlClient conn, String ledgerCode, String key) {
        return first(conn, "SELECT * FROM ledger_tx WHERE ledger_code = ? AND idempotency_key = ?", ledgerCode, key)
                .map(row -> row == null ? null : LedgerRows.transaction(row));
    }

    private static Future<Posting> details(SqlClient conn, LedgerTx tx) {
        return query(conn, "SELECT * FROM ledger_entry WHERE tx_id = ? ORDER BY id ASC", tx.id())
                .map(result -> new Posting(tx, rows(result, LedgerRows::entry)));
    }

    static void validateHeader(String ledger, String key, String bizType, String bizRefId, String memo, String createdBy) {
        text(ledger, 64, "ledgerCode");
        text(key, 128, "idempotencyKey");
        optional(bizType, 64, "bizType");
        optional(bizRefId, 128, "bizRefId");
        optional(memo, 512, "memo");
        optional(createdBy, 64, "createdBy");
    }

    static JsonObject copyMetadata(JsonObject metadata) {
        return metadata == null ? null : metadata.copy();
    }

    static void validateEntry(EntryCommand entry) {
        required(entry, "entry");
        positiveId(entry.accountId());
        text(entry.assetCode(), 32, "assetCode");
        required(entry.direction(), "direction");
        require(entry.amount() > 0, "Entry amount must be positive");
    }

    private static List<EntryCommand> validateEntries(List<EntryCommand> entries) {
        require(entries != null && entries.size() >= 2, "At least two entries are required");
        var net = new HashMap<String, BigInteger>();
        for (EntryCommand entry : entries) {
            validateEntry(entry);
            long amount = entry.direction() == Direction.DEBIT ? entry.amount() : -entry.amount();
            net.merge(entry.assetCode(), BigInteger.valueOf(amount), BigInteger::add);
        }
        if (net.values().stream().anyMatch(value -> value.signum() != 0)) {
            throw error(LEDGER_UNBALANCED_TX, "Debits and credits must balance independently for every asset");
        }
        return List.copyOf(entries);
    }

    record Draft(String ledgerCode, String key, TxType type, String bizType, String bizRefId, Long reversalOf,
                 String hash, String memo, JsonObject metadata, String createdBy, List<EntryCommand> entries) {}

    static final class DuplicateTx extends RuntimeException {
        DuplicateTx(Throwable cause) {
            super(cause);
        }
    }
}
