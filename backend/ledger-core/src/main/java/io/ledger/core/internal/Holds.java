package io.ledger.core.internal;

import io.ledger.core.command.CreateHoldCommand;
import io.ledger.core.command.EntryCommand;
import io.ledger.core.command.HoldQuery;
import io.ledger.core.command.SettleHoldCommand;
import io.ledger.core.command.VoidHoldCommand;
import io.ledger.core.model.*;
import io.ledger.core.service.LedgerHoldService;
import io.vertx.core.Future;
import io.vertx.core.json.JsonObject;
import io.vertx.sqlclient.Pool;
import io.vertx.sqlclient.SqlClient;
import java.math.BigInteger;
import java.time.Instant;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.List;

import static io.ledger.core.error.LedgerErrorCode.*;
import static io.ledger.core.internal.LedgerSql.*;
import static io.ledger.core.internal.PostingService.validateHeader;

final class Holds implements LedgerHoldService {
    private static final Instant MIN_DATETIME = Instant.parse("1000-01-01T00:00:00Z");
    private static final Instant MAX_DATETIME_EXCLUSIVE = Instant.parse("+10000-01-01T00:00:00Z");
    private final Pool pool;

    Holds(Pool pool) {
        this.pool = pool;
    }

    @Override
    public Future<Hold> createHold(CreateHoldCommand command) {
        return checked(() -> {
            required(command, "command");
            validateHeader(command.ledgerCode(), command.idempotencyKey(), command.bizType(), command.bizRefId(),
                    command.memo(), null);
            positiveId(command.accountId());
            text(command.assetCode(), 32, "assetCode");
            require(command.holdAmount() > 0, "Hold amount must be positive");
            Instant expiresAt = required(command.expiresAt(), "expiresAt");
            require(!expiresAt.isBefore(MIN_DATETIME) && expiresAt.isBefore(MAX_DATETIME_EXCLUSIVE),
                    "expiresAt is outside the MySQL DATETIME range");
            LocalDateTime expiry = utc(expiresAt);
            JsonObject metadata = PostingService.copyMetadata(command.metadata());
            String hash = PayloadHash.hash(command.ledgerCode(), command.idempotencyKey(), command.accountId(),
                    command.assetCode(), command.holdAmount(), expiry.toString(), command.bizType(), command.bizRefId(),
                    command.memo(), PayloadHash.metadata(metadata));
            return pool.withTransaction(conn -> byKey(conn, command.ledgerCode(), command.idempotencyKey()).compose(existing -> {
                if (existing != null) return Future.succeededFuture(replay(existing, hash));
                return Accounts.lock(conn, List.of(command.accountId())).compose(locked -> {
                    var time = now();
                    return query(conn, """
                            INSERT INTO ledger_hold (ledger_code, idempotency_key, account_id, asset_code, hold_amount,
                                status, biz_type, biz_ref_id, payload_hash, memo, metadata_json, expires_at, created_at, updated_at)
                            VALUES (?, ?, ?, ?, ?, 'OPEN', ?, ?, ?, ?, ?, ?, ?, ?)
                            """, command.ledgerCode(), command.idempotencyKey(), command.accountId(), command.assetCode(),
                            command.holdAmount(), command.bizType(), command.bizRefId(), hash, command.memo(), metadata,
                            expiry, time, time).compose(inserted -> {
                        require(expiry.isAfter(time), "expiresAt must be in the future");
                        Account account = Accounts.activeAccount(locked, command.ledgerCode(), command.accountId(), command.assetCode());
                        long frozen = add(account.frozen(), command.holdAmount());
                        if (account.overdraftPolicy() != OverdraftPolicy.ALLOW && account.balance() < frozen) {
                            throw error(LEDGER_INSUFFICIENT_BALANCE, "Insufficient available balance for hold: " + account.id());
                        }
                        return updateFrozen(conn, account, frozen)
                                .compose(ignored -> find(conn, command.ledgerCode(), insertedId(inserted), ""));
                    });
                });
            })).recover(cause -> {
                if (!duplicate(cause)) return Future.failedFuture(cause);
                return byKey(pool, command.ledgerCode(), command.idempotencyKey()).compose(existing ->
                        existing == null ? Future.failedFuture(cause) : Future.succeededFuture(replay(existing, hash)));
            });
        });
    }

    @Override
    public Future<Hold> settleHold(SettleHoldCommand command) {
        return checked(() -> {
            required(command, "command");
            validateHeader(command.ledgerCode(), command.idempotencyKey(), null, null, command.memo(), command.createdBy());
            positiveId(command.holdId());
            require(command.settledAmount() >= 0, "Settlement amount must be nonnegative");
            var legs = command.counterpartEntries() == null ? List.<EntryCommand>of() : new ArrayList<>(command.counterpartEntries());
            JsonObject metadata = PostingService.copyMetadata(command.metadata());
            return pool.withTransaction(conn -> find(conn, command.ledgerCode(), command.holdId(), " FOR UPDATE").compose(hold -> {
                if (hold.status() == HoldStatus.SETTLED) {
                    return PostingService.find(conn, hold.ledgerCode(), hold.settleTxId()).map(tx -> {
                        if (!tx.idempotencyKey().equals(command.idempotencyKey())) throw invalidState(hold);
                        return hold;
                    });
                }
                if (hold.status() != HoldStatus.OPEN) throw invalidState(hold);
                require(command.settledAmount() <= hold.holdAmount(), "Settlement amount exceeds hold amount");
                if (command.settledAmount() == 0) {
                    require(legs.isEmpty(), "Zero settlement requires no counterpart entries");
                    return release(conn, hold, HoldStatus.VOIDED);
                }
                return settle(conn, hold, command, legs, metadata);
            })).recover(cause -> cause instanceof PostingService.DuplicateTx
                    ? Future.failedFuture(error(LEDGER_IDEMPOTENCY_CONFLICT, "Settlement transaction key is already in use"))
                    : Future.failedFuture(cause));
        });
    }

    private Future<Hold> settle(SqlClient conn, Hold hold, SettleHoldCommand command, List<EntryCommand> legs,
                                JsonObject metadata) {
        BigInteger total = BigInteger.ZERO;
        var ids = new ArrayList<Long>();
        ids.add(hold.accountId());
        for (EntryCommand leg : legs) {
            PostingService.validateEntry(leg);
            require(leg.accountId() != hold.accountId(), "Settlement counterpart must differ from source account");
            require(leg.assetCode().equals(hold.assetCode()), "Settlement counterpart asset must match hold asset");
            total = total.add(BigInteger.valueOf(leg.amount()));
            ids.add(leg.accountId());
        }
        if (!total.equals(BigInteger.valueOf(command.settledAmount()))) {
            throw error(LEDGER_UNBALANCED_TX, "Settlement counterpart total must equal the settled amount");
        }
        String hash = PayloadHash.hash(command.ledgerCode(), command.idempotencyKey(), TxType.HOLD_SETTLE, hold.id(),
                command.settledAmount(), command.memo(), PayloadHash.metadata(metadata), command.createdBy(), legs);
        return Accounts.lock(conn, ids).compose(locked -> {
            Account account = Accounts.activeAccount(locked, hold.ledgerCode(), hold.accountId(), hold.assetCode());
            Direction sourceDirection = account.normalSide().opposite();
            var entries = new ArrayList<EntryCommand>();
            entries.add(new EntryCommand(account.id(), hold.assetCode(), sourceDirection, command.settledAmount()));
            for (EntryCommand leg : legs) {
                if (leg.direction() != sourceDirection.opposite()) {
                    throw error(LEDGER_UNBALANCED_TX, "Settlement entries must offset the source direction");
                }
                entries.add(leg);
            }
            var draft = new PostingService.Draft(hold.ledgerCode(), command.idempotencyKey(), TxType.HOLD_SETTLE,
                    hold.bizType(), hold.bizRefId(), null, hash, command.memo(), metadata, command.createdBy(), entries);
            return PostingService.write(conn, draft, locked, hold)
                    .compose(posting -> updateHold(conn, hold, HoldStatus.SETTLED, command.settledAmount(), posting.transaction().id()));
        });
    }

    @Override
    public Future<Hold> voidHold(VoidHoldCommand command) {
        return checked(() -> {
            required(command, "command");
            text(command.ledgerCode(), 64, "ledgerCode");
            positiveId(command.holdId());
            if (command.idempotencyKey() != null) text(command.idempotencyKey(), 128, "idempotencyKey");
            optional(command.memo(), 512, "memo");
            return pool.withTransaction(conn -> find(conn, command.ledgerCode(), command.holdId(), " FOR UPDATE").compose(hold -> {
                JsonObject action = command.idempotencyKey() == null ? null
                        : new JsonObject().put("key", command.idempotencyKey()).put("memo", command.memo());
                if (hold.status() == HoldStatus.VOIDED) {
                    var previous = hold.metadata() == null ? null : hold.metadata().getValue("_voidAction");
                    if (action == null || action.equals(previous)) return Future.succeededFuture(hold);
                    if (previous instanceof JsonObject saved && command.idempotencyKey().equals(saved.getValue("key")))
                        throw error(LEDGER_IDEMPOTENCY_CONFLICT, "Hold release key has a different payload");
                    throw invalidState(hold);
                }
                if (hold.status() != HoldStatus.OPEN) throw invalidState(hold);
                if (action == null) return release(conn, hold, HoldStatus.VOIDED);
                var metadata = hold.metadata() == null ? new JsonObject() : hold.metadata().copy();
                metadata.put("_voidAction", action);
                return query(conn, "UPDATE ledger_hold SET metadata_json = ? WHERE id = ?", metadata, hold.id())
                        .compose(ignored -> release(conn, hold, HoldStatus.VOIDED));
            }));
        });
    }

    @Override
    public Future<Hold> getHold(long holdId) {
        return checked(() -> {
            positiveId(holdId);
            return find(pool, null, holdId, "");
        });
    }

    @Override
    public Future<Hold> getHold(String ledgerCode, long holdId) {
        return checked(() -> {
            text(ledgerCode, 64, "ledgerCode");
            positiveId(holdId);
            return find(pool, ledgerCode, holdId, "");
        });
    }

    @Override
    public Future<Page<Hold>> listHolds(HoldQuery query) {
        return checked(() -> {
            required(query, "query");
            var filter = new Filter().equal("ledger_code", query.ledgerCode()).equal("account_id", query.accountId())
                    .equal("status", query.status()).equal("biz_type", query.bizType()).equal("biz_ref_id", query.bizRefId());
            return pool.withTransaction(conn -> filter.page(conn, "ledger_hold", "*", "created_at DESC, id DESC",
                    query.page(), query.pageSize(), LedgerRows::hold));
        });
    }

    @Override
    public Future<Integer> expireOverdueHolds(int batchSize) {
        return checked(() -> {
            require(batchSize > 0, "batchSize must be positive");
            return query(pool, """
                    SELECT id FROM ledger_hold WHERE status = 'OPEN' AND expires_at <= UTC_TIMESTAMP(3)
                    ORDER BY expires_at ASC, id ASC LIMIT ?
                    """, batchSize).compose(candidates -> {
                Future<Integer> count = Future.succeededFuture(0);
                for (var candidate : candidates) {
                    long id = candidate.getLong("id");
                    count = count.compose(current -> pool.withTransaction(conn -> first(conn, """
                            SELECT *, expires_at <= UTC_TIMESTAMP(3) AS due
                            FROM ledger_hold WHERE id = ? FOR UPDATE
                            """, id).compose(row -> {
                        if (row == null || !row.getBoolean("due") || !"OPEN".equals(row.getString("status"))) {
                            return Future.succeededFuture(current);
                        }
                        return release(conn, LedgerRows.hold(row), HoldStatus.EXPIRED).map(current + 1);
                    })));
                }
                return count;
            });
        });
    }

    private static Future<Hold> release(SqlClient conn, Hold hold, HoldStatus status) {
        return Accounts.find(conn, hold.ledgerCode(), hold.accountId(), " FOR UPDATE")
                .compose(account -> updateFrozen(conn, account, releasedFrozen(account, hold)))
                .compose(ignored -> updateHold(conn, hold, status, 0, null));
    }

    static long releasedFrozen(Account account, Hold hold) {
        if (account.frozen() < hold.holdAmount()) {
            throw error(LEDGER_HOLD_INVALID_STATE, "Frozen balance is smaller than the hold: " + hold.id());
        }
        return account.frozen() - hold.holdAmount();
    }

    private static Future<Void> updateFrozen(SqlClient conn, Account account, long frozen) {
        return query(conn, "UPDATE ledger_account SET frozen = ?, version = ?, updated_at = ? WHERE id = ?",
                frozen, add(account.version(), 1), now(), account.id()).mapEmpty();
    }

    private static Future<Hold> updateHold(SqlClient conn, Hold hold, HoldStatus status, long amount, Long txId) {
        return query(conn, """
                UPDATE ledger_hold SET status = ?, settled_amount = ?, settle_tx_id = ?, updated_at = ? WHERE id = ?
                """, status.name(), amount, txId, now(), hold.id())
                .compose(ignored -> find(conn, hold.ledgerCode(), hold.id(), ""));
    }

    private static Future<Hold> find(SqlClient conn, String ledgerCode, long id, String lockingClause) {
        String sql = "SELECT * FROM ledger_hold WHERE id = ?";
        var lookup = ledgerCode == null ? first(conn, sql + lockingClause, id)
                : first(conn, sql + " AND ledger_code = ?" + lockingClause, id, ledgerCode);
        return lookup.map(row -> {
            if (row == null) throw error(LEDGER_HOLD_NOT_FOUND, "Hold does not exist in ledger: " + id);
            return LedgerRows.hold(row);
        });
    }

    private static Future<Hold> byKey(SqlClient conn, String ledgerCode, String key) {
        return first(conn, "SELECT * FROM ledger_hold WHERE ledger_code = ? AND idempotency_key = ?", ledgerCode, key)
                .map(row -> row == null ? null : LedgerRows.hold(row));
    }

    private static Hold replay(Hold existing, String hash) {
        if (!existing.payloadHash().equals(hash)) {
            throw error(LEDGER_IDEMPOTENCY_CONFLICT, "Hold key has a different payload");
        }
        return existing;
    }

    private static RuntimeException invalidState(Hold hold) {
        return error(LEDGER_HOLD_INVALID_STATE, "Hold has already reached " + hold.status() + ": " + hold.id());
    }
}
