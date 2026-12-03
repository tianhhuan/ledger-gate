package io.ledger.core.service;

import io.ledger.core.command.PostTxCommand;
import io.ledger.core.command.ReverseTxCommand;
import io.ledger.core.command.TransactionQuery;
import io.ledger.core.model.LedgerTx;
import io.ledger.core.model.Page;
import io.ledger.core.model.Posting;
import io.vertx.core.Future;

public interface LedgerPostingService {
    Future<Posting> postTransaction(PostTxCommand command);
    Future<Posting> reverseTransaction(ReverseTxCommand command);
    Future<Posting> getTransaction(long txId);
    Future<Posting> getTransaction(String ledgerCode, long txId);
    Future<Page<LedgerTx>> listTransactions(TransactionQuery query);
}
