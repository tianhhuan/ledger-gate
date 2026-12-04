package io.adminplatform.extension.ledger;

import io.adminplatform.api.ApiException;
import io.ledger.core.LedgerFacade;
import io.ledger.core.command.EntryCommand;
import io.ledger.core.command.PostTxCommand;
import io.ledger.core.model.Direction;
import io.ledger.core.model.TxType;
import io.vertx.core.Future;
import io.vertx.core.json.JsonArray;
import io.vertx.core.json.JsonObject;
import java.math.BigDecimal;
import java.math.BigInteger;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;

import static io.adminplatform.extension.ledger.PostingRuleEngine.*;
import static io.adminplatform.extension.ledger.PostingRuleRepository.*;

final class PostingRuleService {
    private record Resolved(Allocation allocation, Account account, String memo) {
        JsonObject json() {
            Leg leg = allocation.leg();
            return new JsonObject().put("legOrder", leg.order()).put("direction", leg.direction().name())
                    .put("accountId", Long.toString(account.id())).put("accountCode", account.code())
                    .put("accountName", account.name()).put("amount", Long.toString(allocation.amount()))
                    .put("calcMode", leg.mode().name()).put("memo", memo);
        }
    }

    private record Expansion(Rule rule, BigInteger amount, int skippedZeroLegs, List<Resolved> entries) {
        JsonObject json() {
            return new JsonObject().put("ruleCode", rule.code()).put("ruleVersion", rule.version())
                    .put("ledgerCode", rule.ledgerCode()).put("assetCode", rule.assetCode()).put("txType", rule.txType().name())
                    .put("amount", amount.toString()).put("totalDebit", amount.toString()).put("totalCredit", amount.toString())
                    .put("balanced", true).put("skippedZeroLegs", skippedZeroLegs)
                    .put("entries", LedgerJson.array(entries, Resolved::json));
        }
    }

    private final PostingRuleRepository rules;
    private final LedgerFacade facade;

    private final LedgerPeriodService periods;

    PostingRuleService(PostingRuleRepository rules, LedgerFacade facade, LedgerPeriodService periods) {
        this.rules = rules;
        this.facade = facade;
        this.periods = periods;
    }

    Future<JsonObject> list(String ledger, Boolean enabled, String keyword, long page, int size) {
        return rules.list(ledger, enabled, keyword, page, size).map(result -> new JsonObject()
                .put("items", LedgerJson.array(result.items(), PostingRuleService::json))
                .put("total", result.total()).put("page", page).put("pageSize", size));
    }

    Future<JsonObject> create(JsonObject request, String actor) {
        Definition definition = definition(request);
        return facade.assets().getAsset(definition.assetCode()).compose(asset ->
                rules.create(request.getString("ledgerCode"), request.getString("ruleCode"), definition, actor))
                .map(PostingRuleService::json);
    }

    Future<JsonObject> update(long id, JsonObject request, String actor) {
        Definition definition = definition(request);
        return facade.assets().getAsset(definition.assetCode()).compose(asset -> rules.update(id, definition, actor))
                .map(PostingRuleService::json);
    }

    Future<JsonObject> get(long id) {
        return rules.get(id).map(PostingRuleService::json);
    }

    Future<JsonObject> setEnabled(long id, boolean enabled, String actor) {
        return rules.setEnabled(id, enabled, actor).map(PostingRuleService::json);
    }

    Future<JsonObject> preview(String code, JsonObject request) {
        return expand(code, request, false).map(Expansion::json);
    }

    Future<JsonObject> execute(String code, JsonObject request, String actor) {
        return expand(code, request, true).compose(expansion -> {
            Rule rule = expansion.rule();
            String key = request.getString("idempotencyKey");
            JsonObject metadata = request.getJsonObject("metadata", new JsonObject()).copy()
                    .put("ruleId", Long.toString(rule.id())).put("ruleCode", rule.code())
                    .put("ruleVersion", rule.version()).put("inputAmount", expansion.amount().toString());
            metadata.remove("_entryMemos");
            if (expansion.entries().stream().anyMatch(entry -> entry.memo() != null)) {
                metadata.put("_entryMemos", new JsonArray(expansion.entries().stream().map(Resolved::memo).toList()));
            }
            var entries = expansion.entries().stream().map(entry -> new EntryCommand(entry.account().id(),
                    rule.assetCode(), entry.allocation().leg().direction(), entry.allocation().amount())).toList();
            return periods.post(rule.ledgerCode(), () -> facade.posting().postTransaction(
                    new PostTxCommand(rule.ledgerCode(), key, rule.txType(), entries, request.getString("bizType"),
                            request.getString("bizRefId"), request.getString("memo"), metadata, actor)));
        }).map(LedgerJson::posting);
    }

    private Future<Expansion> expand(String code, JsonObject request, boolean executing) {
        BigInteger amount = positiveAmount(request.getString("amount"), "amount");
        var params = new HashMap<String, String>();
        request.getJsonObject("accountParams", new JsonObject()).forEach(param -> {
            if (!(param.getValue() instanceof String value))
                throw new Invalid("accountParams/" + param.getKey(), "Account parameter must be a string");
            params.put(param.getKey(), value);
        });
        return rules.get(request.getString("ledgerCode"), code).compose(rule -> {
            if (executing && !rule.enabled()) throw ApiException.conflict("Posting rule is disabled");
            Split split = split(rule.legs(), amount);
            var codes = new LinkedHashMap<Leg, String>();
            for (Leg leg : rule.legs()) {
                String accountCode = leg.resolver() == Resolver.FIXED ? leg.accountRef() : params.get(leg.accountRef());
                if (accountCode == null || accountCode.isBlank() || length(accountCode) > 128)
                    throw new Invalid(accountField(leg), "An account code of 1 to 128 characters is required");
                codes.put(leg, accountCode);
            }
            return rules.accounts(rule.ledgerCode(), codes.values().stream().distinct().toList()).map(accounts -> {
                codes.forEach((leg, accountCode) -> {
                    Account account = accounts.get(accountCode);
                    if (account == null) throw new ApiException(404, "LEDGER_ACCOUNT_NOT_FOUND",
                            "Account does not exist in the rule ledger: " + accountCode);
                    if (!rule.assetCode().equals(account.assetCode()))
                        throw new Invalid(accountField(leg), "Account asset must match the posting rule asset");
                });
                var entries = split.entries().stream().map(allocation -> {
                    Leg leg = allocation.leg();
                    String memo = memo(leg, params, amount, code, request.getString("memo"));
                    if (memo != null && length(memo) > 512)
                        throw new Invalid("legs/" + leg.order() + "/memoTemplate", "Expanded memo exceeds 512 characters");
                    return new Resolved(allocation, accounts.get(codes.get(leg)), memo);
                }).toList();
                return new Expansion(rule, amount, split.skippedZeroLegs(), entries);
            });
        });
    }

    private static String accountField(Leg leg) {
        return leg.resolver() == Resolver.PARAM ? "accountParams/" + leg.accountRef() : "legs/" + leg.order() + "/accountRef";
    }

    private static Definition definition(JsonObject request) {
        var legs = new ArrayList<Leg>();
        JsonArray input = request.getJsonArray("legs");
        for (int index = 0; index < input.size(); index++) {
            JsonObject leg = input.getJsonObject(index);
            String field = "legs/" + index + "/";
            int order;
            try {
                order = new BigDecimal(leg.getNumber("legOrder").toString()).intValueExact();
            } catch (ArithmeticException error) {
                throw new Invalid(field + "legOrder", "Leg order exceeds signed 32-bit range");
            }
            legs.add(new Leg(order, Direction.valueOf(leg.getString("direction")),
                    Resolver.valueOf(leg.getString("accountResolver")), leg.getString("accountRef"),
                    Mode.valueOf(leg.getString("calcMode")), ratio(leg, "ratioNumerator", field),
                    ratio(leg, "ratioDenominator", field), leg.getString("memoTemplate")));
        }
        return new Definition(request.getString("name"), request.getString("assetCode"), TxType.valueOf(request.getString("txType")),
                request.getString("description"), request.getBoolean("enabled"), validate(legs));
    }

    private static BigInteger ratio(JsonObject leg, String name, String field) {
        String value = leg.getString(name);
        return value == null ? null : positiveAmount(value, field + name);
    }

    private static JsonObject json(Rule rule) {
        var row = rule.header();
        return new JsonObject().put("id", Long.toString(rule.id())).put("ledgerCode", rule.ledgerCode())
                .put("ruleCode", rule.code()).put("name", row.getString("name")).put("assetCode", rule.assetCode())
                .put("txType", rule.txType().name()).put("enabled", rule.enabled()).put("version", rule.version())
                .put("description", row.getString("description")).put("createdBy", row.getString("created_by"))
                .put("updatedBy", row.getString("updated_by"))
                .put("createdAt", LedgerJson.utc(row.getLocalDateTime("created_at").toInstant(ZoneOffset.UTC)))
                .put("updatedAt", LedgerJson.utc(row.getLocalDateTime("updated_at").toInstant(ZoneOffset.UTC)))
                .put("legs", LedgerJson.array(rule.legs(), leg -> new JsonObject().put("legOrder", leg.order())
                        .put("direction", leg.direction().name()).put("accountResolver", leg.resolver().name())
                        .put("accountRef", leg.accountRef()).put("calcMode", leg.mode().name())
                        .put("ratioNumerator", leg.numerator() == null ? null : leg.numerator().toString())
                        .put("ratioDenominator", leg.denominator() == null ? null : leg.denominator().toString())
                        .put("memoTemplate", leg.memoTemplate())));
    }
}
