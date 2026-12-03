package io.ledger.core.internal;

import io.ledger.core.command.AccountQuery;
import io.ledger.core.command.CreateAccountCommand;
import io.ledger.core.model.*;
import io.ledger.core.service.LedgerAccountService;
import io.vertx.core.Future;
import io.vertx.core.json.JsonObject;
import io.vertx.sqlclient.Pool;
import io.vertx.sqlclient.SqlClient;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Objects;

import static io.ledger.core.error.LedgerErrorCode.*;
import static io.ledger.core.internal.LedgerSql.*;

final class Accounts implements LedgerAccountService {
    private final Pool pool;

    Accounts(Pool pool) {
        this.pool = pool;
    }

    @Override
    public Future<Account> createOrGetAccount(CreateAccountCommand command) {
        return checked(() -> {
            required(command, "command");
            text(command.ledgerCode(), 64, "ledgerCode");
            text(command.accountCode(), 128, "accountCode");
            text(command.name(), 128, "name");
            text(command.assetCode(), 32, "assetCode");
            required(command.accountType(), "accountType");
            required(command.normalSide(), "normalSide");
            if (command.ownerType() != null || command.ownerId() != null) {
                text(command.ownerType(), 32, "ownerType");
                text(command.ownerId(), 64, "ownerId");
            }
            var policy = Objects.requireNonNullElse(command.overdraftPolicy(), OverdraftPolicy.FORBID);
            JsonObject metadata = command.metadata() == null ? null : command.metadata().copy();
            return pool.withTransaction(conn -> byCode(conn, command).compose(existing -> {
                if (existing != null) return Future.succeededFuture(sameAccount(existing, command, policy));
                return Assets.find(conn, command.assetCode(), " FOR SHARE").compose(asset -> {
                    if (!asset.enabled()) throw error(LEDGER_INVALID_ARGUMENT, "Asset is disabled: " + asset.assetCode());
                    var time = now();
                    return query(conn, """
                            INSERT INTO ledger_account
                                (ledger_code, account_code, name, asset_code, account_type, normal_side,
                                 owner_type, owner_id, overdraft_policy, metadata_json, created_at, updated_at)
                            VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
                            """, command.ledgerCode(), command.accountCode(), command.name(), command.assetCode(),
                            command.accountType().name(), command.normalSide().name(), command.ownerType(), command.ownerId(),
                            policy.name(), metadata, time, time)
                            .compose(inserted -> find(conn, command.ledgerCode(), insertedId(inserted), ""));
                });
            })).recover(cause -> {
                if (!duplicate(cause)) return Future.failedFuture(cause);
                return byCode(pool, command).map(existing -> {
                    if (existing == null) throw error(LEDGER_ACCOUNT_CONFLICT, "Account key is already in use");
                    return sameAccount(existing, command, policy);
                });
            });
        });
    }

    private static Future<Account> byCode(SqlClient client, CreateAccountCommand command) {
        return first(client, "SELECT * FROM ledger_account WHERE ledger_code = ? AND account_code = ?",
                command.ledgerCode(), command.accountCode()).map(row -> row == null ? null : LedgerRows.account(row));
    }

    private static Account sameAccount(Account account, CreateAccountCommand command, OverdraftPolicy policy) {
        if (!account.assetCode().equals(command.assetCode()) || account.accountType() != command.accountType()
                || account.normalSide() != command.normalSide() || account.overdraftPolicy() != policy
                || !Objects.equals(account.ownerType(), command.ownerType()) || !Objects.equals(account.ownerId(), command.ownerId())) {
            throw error(LEDGER_ACCOUNT_CONFLICT, "Account code already has different accounting attributes");
        }
        return account;
    }

    @Override
    public Future<Account> getAccount(long accountId) {
        return checked(() -> {
            positiveId(accountId);
            return find(pool, null, accountId, "");
        });
    }

    @Override
    public Future<Account> getAccount(String ledgerCode, long accountId) {
        return checked(() -> {
            text(ledgerCode, 64, "ledgerCode");
            positiveId(accountId);
            return find(pool, ledgerCode, accountId, "");
        });
    }

    @Override
    public Future<Account> updateAccountStatus(String ledgerCode, long accountId, AccountStatus status) {
        return checked(() -> {
            text(ledgerCode, 64, "ledgerCode");
            positiveId(accountId);
            required(status, "status");
            return pool.withTransaction(conn -> find(conn, ledgerCode, accountId, " FOR UPDATE").compose(account -> {
                if (status == account.status()) return Future.succeededFuture(account);
                Future<Void> safeToUpdate = Future.succeededFuture();
                if (status == AccountStatus.CLOSED) {
                    require(account.balance() == 0 && account.frozen() == 0, "Closing requires zero balance and frozen funds");
                    // The account lock serializes this check with every hold writer.
                    safeToUpdate = first(conn, "SELECT id FROM ledger_hold WHERE account_id = ? AND status = 'OPEN' LIMIT 1",
                            accountId).map(open -> {
                        require(open == null, "Closing requires all holds to be released");
                        return null;
                    });
                }
                long version = add(account.version(), 1);
                return safeToUpdate.compose(ignored -> query(conn, """
                        UPDATE ledger_account SET status = ?, updated_at = ?, version = ? WHERE id = ?
                        """, status.name(), now(), version, accountId)).compose(ignored -> find(conn, ledgerCode, accountId, ""));
            }));
        });
    }

    @Override
    public Future<Page<Account>> listAccounts(AccountQuery query) {
        return checked(() -> {
            required(query, "query");
            var filter = new Filter().equal("ledger_code", query.ledgerCode()).equal("asset_code", query.assetCode())
                    .equal("account_type", query.accountType()).equal("owner_type", query.ownerType())
                    .equal("owner_id", query.ownerId()).equal("status", query.status());
            if (query.keyword() != null && !query.keyword().isBlank()) {
                String keyword = query.keyword();
                filter.where("(LOCATE(?, account_code) > 0 OR LOCATE(?, name) > 0 OR LOCATE(?, CAST(id AS CHAR)) > 0 OR LOCATE(?, owner_id) > 0)",
                        keyword, keyword, keyword, keyword);
            }
            return pool.withTransaction(conn -> filter.page(conn, "ledger_account", "*", "id DESC",
                    query.page(), query.pageSize(), LedgerRows::account));
        });
    }

    @Override
    public Future<Page<StatementEntry>> listAccountEntries(String ledgerCode, long accountId, int page, int pageSize) {
        return checked(() -> {
            text(ledgerCode, 64, "ledgerCode");
            positiveId(accountId);
            return pool.withTransaction(conn -> find(conn, ledgerCode, accountId, "").compose(account ->
                    new Filter().equal("e.account_id", accountId).equal("e.ledger_code", ledgerCode)
                            .page(conn, "ledger_entry e JOIN ledger_tx t ON t.id = e.tx_id",
                                    "e.*, t.tx_type, t.biz_type, t.biz_ref_id, t.memo",
                                    "e.created_at DESC, e.id DESC", page, pageSize, LedgerRows::statement)));
        });
    }

    static Future<Account> find(SqlClient conn, String ledgerCode, long id, String lockingClause) {
        String sql = "SELECT * FROM ledger_account WHERE id = ?";
        var lookup = ledgerCode == null ? first(conn, sql + lockingClause, id)
                : first(conn, sql + " AND ledger_code = ?" + lockingClause, id, ledgerCode);
        return lookup.map(row -> {
            if (row == null) throw error(LEDGER_ACCOUNT_NOT_FOUND, "Account does not exist in ledger: " + id);
            return LedgerRows.account(row);
        });
    }

    static Future<Map<Long, Account>> lock(SqlClient conn, Collection<Long> ids) {
        Object[] ordered = ids.stream().distinct().sorted().toArray();
        return query(conn, "SELECT * FROM ledger_account FORCE INDEX (PRIMARY) WHERE id IN ("
                + marks(ordered.length) + ") ORDER BY id ASC FOR UPDATE", ordered).map(result -> {
            var accounts = new LinkedHashMap<Long, Account>();
            result.forEach(row -> {
                Account account = LedgerRows.account(row);
                accounts.put(account.id(), account);
            });
            return accounts;
        });
    }

    static Account activeAccount(Map<Long, Account> locked, String ledgerCode, long id, String assetCode) {
        Account account = locked.get(id);
        if (account == null || !account.ledgerCode().equals(ledgerCode)) {
            throw error(LEDGER_ACCOUNT_NOT_FOUND, "Account does not exist in ledger: " + id);
        }
        require(account.assetCode().equals(assetCode), "Asset does not match account: " + id);
        if (account.status() != AccountStatus.ACTIVE) {
            throw error(LEDGER_ACCOUNT_NOT_ACTIVE, "Account is not active: " + id);
        }
        return account;
    }
}
