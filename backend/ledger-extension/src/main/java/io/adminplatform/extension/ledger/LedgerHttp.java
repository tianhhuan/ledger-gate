package io.adminplatform.extension.ledger;

import io.adminplatform.api.ApiException;
import io.adminplatform.api.AuthCommands.Identity;
import io.ledger.core.LedgerFacade;
import io.ledger.core.command.*;
import io.ledger.core.error.LedgerException;
import io.ledger.core.model.*;
import io.vertx.core.Future;
import io.vertx.core.json.JsonArray;
import io.vertx.core.json.JsonObject;
import io.vertx.ext.web.RoutingContext;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.function.Function;
import java.util.stream.Collectors;

final class LedgerHttp {
    private record Leg(long id, Direction direction, long amount) {}

    private final LedgerFacade facade;

    private final PostingRuleService rules;

    private final LedgerPeriodService periods;

    LedgerHttp(LedgerFacade facade, PostingRuleService rules, LedgerPeriodService periods) {
        this.facade = facade;
        this.rules = rules;
        this.periods = periods;
    }

    Map<String, Function<RoutingContext, Future<?>>> handlers() {
        Map<String, Function<RoutingContext, Future<?>>> operations = Map.ofEntries(
                Map.entry("listLedgerAssets", ctx -> facade.assets().listAssets(null)
                        .map(items -> LedgerJson.array(items, LedgerJson::asset))),
                Map.entry("createLedgerAsset", this::createAsset),
                Map.entry("updateLedgerAsset", this::updateAsset),
                Map.entry("listLedgerAccounts", this::listAccounts),
                Map.entry("createLedgerAccount", this::createAccount),
                Map.entry("getLedgerAccount", ctx -> account(ctx).map(LedgerJson::account)),
                Map.entry("updateLedgerAccountStatus", this::updateAccount),
                Map.entry("listLedgerAccountEntries", this::statement),
                Map.entry("listLedgerTransactions", this::listTransactions),
                Map.entry("postLedgerTransaction", this::post),
                Map.entry("getLedgerTransaction", ctx -> facade.posting().getTransaction(id(ctx)).map(LedgerJson::posting)),
                Map.entry("reverseLedgerTransaction", this::reverse),
                Map.entry("listLedgerHolds", this::listHolds),
                Map.entry("voidLedgerHold", this::voidHold),
                Map.entry("listLedgerPostingRules", ctx -> rules.list(text(ctx, "ledgerCode"),
                        (Boolean) parameters(ctx).get("enabled"), text(ctx, "keyword"),
                        ((Number) parameters(ctx).getOrDefault("page", 1)).longValue(),
                        ((Number) parameters(ctx).getOrDefault("size", 20)).intValue())),
                Map.entry("createLedgerPostingRule", ctx -> rules.create(body(ctx), actorId(ctx))),
                Map.entry("getLedgerPostingRule", ctx -> rules.get(ruleId(ctx))),
                Map.entry("updateLedgerPostingRule", ctx -> rules.update(ruleId(ctx), body(ctx), actorId(ctx))),
                Map.entry("updateLedgerPostingRuleEnabled", ctx -> rules.setEnabled(ruleId(ctx), body(ctx).getBoolean("enabled"), actorId(ctx))),
                Map.entry("previewLedgerPostingRule", ctx -> rules.preview(ctx.pathParam("ruleCode"), body(ctx))),
                Map.entry("executeLedgerPostingRule", ctx -> rules.execute(ctx.pathParam("ruleCode"), body(ctx), actorId(ctx))),
                Map.entry("listLedgerPeriods", ctx -> periods.list(text(ctx, "ledgerCode"),
                        label(LedgerPeriodCalculator.Type.class, text(ctx, "periodType"), "periodType"),
                        ((Number) parameters(ctx).getOrDefault("page", 1)).longValue(),
                        ((Number) parameters(ctx).getOrDefault("size", 20)).intValue())),
                Map.entry("closeLedgerPeriod", ctx -> periods.close(body(ctx), actorId(ctx))),
                Map.entry("getLedgerTrialBalance", ctx -> periods.trial(selection(ctx))),
                Map.entry("exportLedgerTrialBalanceCsv", ctx -> periods.export(selection(ctx),
                        (Boolean) parameters(ctx).getOrDefault("bom", true), ctx.response())),
                Map.entry("expireOverdueLedgerHolds", this::expireOverdue),
                Map.entry("reconcileLedger", ctx -> facade.reconciliation().reconcile(body(ctx).getString("ledgerCode"))
                        .map(LedgerJson::reconciliation)));
        return operations.entrySet().stream().collect(Collectors.toUnmodifiableMap(Map.Entry::getKey,
                entry -> ctx -> Future.succeededFuture(ctx).compose(request -> entry.getValue().apply(request).map(value -> (Object) value)).recover(LedgerHttp::failure)));
    }

    private Future<JsonObject> createAsset(RoutingContext ctx) {
        var body = body(ctx);
        String code = body.getString("assetCode");
        String symbol = body.getString("symbol");
        if (symbol == null) symbol = code.substring(0, code.offsetByCodePoints(0, Math.min(16, code.codePointCount(0, code.length()))));
        return facade.assets().registerAsset(new RegisterAssetCommand(code, body.getString("name"),
                body.getInteger("scale"), symbol), body.getBoolean("enabled")).map(LedgerJson::asset);
    }

    private Future<JsonObject> updateAsset(RoutingContext ctx) {
        var body = body(ctx);
        return facade.assets().updateAsset(ctx.pathParam("assetCode"), body.getString("name"),
                body.getInteger("scale"), body.getString("symbol"), body.getBoolean("enabled")).map(LedgerJson::asset);
    }

    private Future<JsonObject> createAccount(RoutingContext ctx) {
        var body = body(ctx);
        String code = body.getString("accountCode", UUID.randomUUID().toString());
        AccountType type = label(AccountType.class, body.getString("accountType"), "accountType");
        Direction side = label(Direction.class, body.getString("normalSide"), "normalSide");
        if (side == null) {
            side = switch (type) {
                case ASSET, EXPENSE -> Direction.DEBIT;
                case LIABILITY, EQUITY, REVENUE -> Direction.CREDIT;
            };
        }
        return facade.accounts().createOrGetAccount(new CreateAccountCommand(body.getString("ledgerCode"), code,
                body.getString("name", code), body.getString("assetCode"), type, side,
                body.getString("ownerType"), body.getString("ownerId"),
                label(OverdraftPolicy.class, body.getString("overdraftPolicy"), "overdraftPolicy"), null))
                .map(LedgerJson::account);
    }

    private Future<JsonObject> listAccounts(RoutingContext ctx) {
        return facade.accounts().listAccounts(new AccountQuery(text(ctx, "ledgerCode"), text(ctx, "assetCode"),
                label(AccountType.class, text(ctx, "accountType"), "accountType"), text(ctx, "ownerType"),
                text(ctx, "ownerId"), label(AccountStatus.class, text(ctx, "status"), "status"),
                text(ctx, "keyword"), page(ctx), pageSize(ctx))).map(page -> LedgerJson.page(page, LedgerJson::account));
    }

    private Future<Account> account(RoutingContext ctx) {
        return facade.accounts().getAccount(id(ctx));
    }

    private Future<JsonObject> updateAccount(RoutingContext ctx) {
        var status = label(AccountStatus.class, body(ctx).getString("status"), "status");
        return account(ctx).compose(account -> facade.accounts().updateAccountStatus(account.ledgerCode(), account.id(), status))
                .map(LedgerJson::account);
    }

    private Future<JsonObject> statement(RoutingContext ctx) {
        int page = page(ctx);
        int size = pageSize(ctx);
        return account(ctx).compose(account -> facade.accounts().listAccountEntries(account.ledgerCode(), account.id(), page, size))
                .map(result -> LedgerJson.page(result, LedgerJson::statement));
    }

    private Future<JsonObject> listTransactions(RoutingContext ctx) {
        Instant from = instant(ctx, "postedFrom");
        Instant to = instant(ctx, "postedTo");
        if (from != null && to != null && !from.isBefore(to))
            throw ApiException.unprocessable("postedTo", "End time must follow start time");
        return facade.posting().listTransactions(new TransactionQuery(text(ctx, "ledgerCode"),
                label(TxType.class, text(ctx, "txType"), "txType"), text(ctx, "bizType"), text(ctx, "bizRefId"),
                page(ctx), pageSize(ctx), from, to)).map(page -> LedgerJson.page(page, LedgerJson::transaction));
    }

    private Future<JsonObject> post(RoutingContext ctx) {
        var body = body(ctx);
        String ledger = body.getString("ledgerCode");
        var entries = body.getJsonArray("entries");
        var legs = new ArrayList<Leg>();
        var memos = new JsonArray();
        var accounts = new LinkedHashMap<Long, Future<Account>>();
        for (int i = 0; i < entries.size(); i++) {
            var entry = entries.getJsonObject(i);
            String path = "entries/" + i + "/";
            long accountId = id(entry.getString("accountId"), path + "accountId");
            long amount = positiveAmount(entry.getString("amount"), path + "amount");
            legs.add(new Leg(accountId, Direction.valueOf(entry.getString("direction")), amount));
            memos.add(entry.getString("memo"));
        }
        TxType type = label(TxType.class, body.getString("txType"), "txType");
        if (type == TxType.REVERSAL || type == TxType.HOLD_SETTLE)
            throw ApiException.unprocessable("txType", "Use the corresponding ledger operation");
        JsonObject metadata = memos.stream().anyMatch(value -> value != null) ? new JsonObject().put("_entryMemos", memos) : null;
        for (Leg leg : legs) accounts.computeIfAbsent(leg.id(), id -> facade.accounts().getAccount(ledger, id));
        return Future.all(List.copyOf(accounts.values())).compose(ignored -> {
            List<EntryCommand> commands = legs.stream().map(leg -> new EntryCommand(leg.id(),
                    accounts.get(leg.id()).result().assetCode(), leg.direction(), leg.amount())).toList();
            return periods.post(ledger, () -> facade.posting().postTransaction(new PostTxCommand(ledger, body.getString("idempotencyKey"),
                    type, commands, body.getString("bizType"), body.getString("bizRefId"),
                    body.getString("memo"), metadata, actorId(ctx))));
        }).map(LedgerJson::posting);
    }

    private Future<JsonObject> reverse(RoutingContext ctx) {
        var body = body(ctx);
        return facade.posting().getTransaction(id(ctx)).compose(posting -> {
            var original = posting.transaction();
            return periods.post(original.ledgerCode(), () -> facade.posting().reverseTransaction(
                    new ReverseTxCommand(original.ledgerCode(), body.getString("idempotencyKey"),
                            original.id(), body.getString("memo"), null, actorId(ctx))));
        })
                .map(LedgerJson::posting);
    }

    private static LedgerPeriodService.Selection selection(RoutingContext ctx) {
        return new LedgerPeriodService.Selection(text(ctx, "ledgerCode"), (Long) parameters(ctx).get("periodId"),
                text(ctx, "assetCode"), instant(ctx, "from"), instant(ctx, "to"));
    }

    private Future<JsonObject> expireOverdue(RoutingContext ctx) {
        var body = body(ctx);
        int limit = body == null ? 100 : ((Number) body.getValue("limit", 100)).intValue();
        return facade.holds().expireOverdueHolds(limit).map(count -> new JsonObject()
                .put("releasedCount", count).put("executedAt", LedgerJson.utc(Instant.now())));
    }

    private Future<JsonObject> listHolds(RoutingContext ctx) {
        String account = text(ctx, "accountId");
        return facade.holds().listHolds(new HoldQuery(text(ctx, "ledgerCode"),
                account == null ? null : id(account, "accountId"), label(HoldStatus.class, text(ctx, "status"), "status"),
                text(ctx, "bizType"), text(ctx, "bizRefId"), page(ctx), pageSize(ctx)))
                .map(page -> LedgerJson.page(page, LedgerJson::hold));
    }

    private Future<JsonObject> voidHold(RoutingContext ctx) {
        var body = body(ctx);
        return facade.holds().getHold(id(ctx)).compose(hold -> facade.holds().voidHold(new VoidHoldCommand(hold.ledgerCode(),
                hold.id(), body.getString("idempotencyKey"), body.getString("memo")))).map(LedgerJson::hold);
    }

    private static Future<Object> failure(Throwable cause) {
        if (cause instanceof PostingRuleEngine.Invalid invalid)
            return Future.failedFuture(ApiException.unprocessable(invalid.field(), invalid.getMessage()));
        if (!(cause instanceof LedgerException error)) return Future.failedFuture(cause);
        int status = switch (error.code()) {
            case LEDGER_INVALID_ARGUMENT, LEDGER_UNBALANCED_TX, LEDGER_ARITHMETIC_OVERFLOW -> 422;
            case LEDGER_ASSET_NOT_FOUND, LEDGER_ACCOUNT_NOT_FOUND, LEDGER_TX_NOT_FOUND, LEDGER_HOLD_NOT_FOUND -> 404;
            case LEDGER_INSUFFICIENT_BALANCE, LEDGER_IDEMPOTENCY_CONFLICT, LEDGER_ACCOUNT_NOT_ACTIVE,
                 LEDGER_ALREADY_REVERSED, LEDGER_HOLD_INVALID_STATE, LEDGER_ACCOUNT_CONFLICT -> 409;
        };
        return Future.failedFuture(new ApiException(status, error.code().name(), error.getMessage()));
    }

    private static long positiveAmount(String value, String field) {
        try {
            long amount = Long.parseLong(value);
            if (amount > 0) return amount;
        } catch (NumberFormatException ignored) {
            // The contract has already validated the decimal string syntax.
        }
        throw ApiException.unprocessable(field, "Amount must be a positive signed 64-bit integer");
    }

    private static long ruleId(RoutingContext ctx) {
        try {
            return Long.parseLong(ctx.pathParam("id"));
        } catch (NumberFormatException outsideStorageRange) {
            throw ApiException.missing();
        }
    }

    private static long id(RoutingContext ctx) {
        return id(ctx.pathParam("id"), "id");
    }

    private static long id(String value, String field) {
        try {
            return Long.parseLong(value);
        } catch (NumberFormatException error) {
            throw ApiException.unprocessable(field, "ID exceeds signed 64-bit range");
        }
    }

    private static <T extends Enum<T>> T label(Class<T> type, String value, String field) {
        if (value == null) return null;
        try {
            return Enum.valueOf(type, value);
        } catch (IllegalArgumentException invalid) {
            throw ApiException.unprocessable(field, "Value is outside the allowed set");
        }
    }

    private static int page(RoutingContext ctx) {
        Number value = (Number) parameters(ctx).getOrDefault("page", 1);
        if (value.longValue() > Integer.MAX_VALUE) throw ApiException.unprocessable("page", "Page exceeds supported range");
        return value.intValue();
    }

    private static int pageSize(RoutingContext ctx) {
        return ((Number) parameters(ctx).getOrDefault("pageSize", 20)).intValue();
    }

    private static Map<String, Object> parameters(RoutingContext ctx) {
        return ctx.get("parameters");
    }

    private static String text(RoutingContext ctx, String field) {
        return (String) parameters(ctx).get(field);
    }

    private static Instant instant(RoutingContext ctx, String field) {
        String value = text(ctx, field);
        return value == null ? null : Instant.parse(value);
    }

    private static JsonObject body(RoutingContext ctx) {
        return ctx.get("jsonBody");
    }

    private static String actorId(RoutingContext ctx) {
        Identity identity = ctx.get("identity");
        return identity.actor().id();
    }
}
