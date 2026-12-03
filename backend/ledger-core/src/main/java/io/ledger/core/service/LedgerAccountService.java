package io.ledger.core.service;

import io.ledger.core.command.AccountQuery;
import io.ledger.core.command.CreateAccountCommand;
import io.ledger.core.model.Account;
import io.ledger.core.model.AccountStatus;
import io.ledger.core.model.Page;
import io.ledger.core.model.StatementEntry;
import io.vertx.core.Future;

public interface LedgerAccountService {
    Future<Account> createOrGetAccount(CreateAccountCommand command);
    Future<Account> getAccount(long accountId);
    Future<Account> getAccount(String ledgerCode, long accountId);
    Future<Account> updateAccountStatus(String ledgerCode, long accountId, AccountStatus status);
    Future<Page<Account>> listAccounts(AccountQuery query);
    Future<Page<StatementEntry>> listAccountEntries(String ledgerCode, long accountId, int page, int pageSize);
}
