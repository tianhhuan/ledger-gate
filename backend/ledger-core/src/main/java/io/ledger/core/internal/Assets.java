package io.ledger.core.internal;

import io.ledger.core.command.RegisterAssetCommand;
import io.ledger.core.model.Asset;
import io.ledger.core.service.LedgerAssetService;
import io.vertx.core.Future;
import io.vertx.sqlclient.SqlClient;
import java.util.List;

import static io.ledger.core.error.LedgerErrorCode.*;
import static io.ledger.core.internal.LedgerSql.*;

final class Assets implements LedgerAssetService {
    private final TxRunner runner;

    Assets(TxRunner runner) {
        this.runner = runner;
    }

    @Override
    public Future<Asset> registerAsset(RegisterAssetCommand command) {
        return registerAsset(command, true);
    }

    @Override
    public Future<Asset> registerAsset(RegisterAssetCommand command, boolean enabled) {
        return checked(() -> {
            required(command, "command");
            text(command.assetCode(), 32, "assetCode");
            text(command.name(), 64, "name");
            text(command.symbol(), 16, "symbol");
            require(command.scale() >= 0 && command.scale() <= 18, "scale must be in 0..18");
            return runner.inTx(conn -> {
                var time = now();
                return query(conn, """
                        INSERT INTO ledger_asset (asset_code, name, scale, symbol, enabled, created_at, updated_at)
                        VALUES (?, ?, ?, ?, ?, ?, ?)
                        ON DUPLICATE KEY UPDATE asset_code = ledger_asset.asset_code
                        """, command.assetCode(), command.name(), command.scale(), command.symbol(), enabled, time, time)
                        .compose(ignored -> find(conn, command.assetCode(), " FOR UPDATE"))
                        .map(asset -> {
                            require(asset.scale() == command.scale(), "Registered asset scale cannot change");
                            return asset;
                        });
            });
        });
    }

    @Override
    public Future<Asset> getAsset(String assetCode) {
        return checked(() -> {
            text(assetCode, 32, "assetCode");
            return find(runner.client(), assetCode, "");
        });
    }

    @Override
    public Future<List<Asset>> listAssets(Boolean enabled) {
        SqlClient client = runner.client();
        var result = enabled == null ? query(client, "SELECT * FROM ledger_asset ORDER BY asset_code")
                : query(client, "SELECT * FROM ledger_asset WHERE enabled = ? ORDER BY asset_code", enabled);
        return result.map(found -> rows(found, LedgerRows::asset));
    }

    @Override
    public Future<Asset> setAssetEnabled(String assetCode, boolean enabled) {
        return updateAsset(assetCode, null, null, null, enabled);
    }

    @Override
    public Future<Asset> updateAsset(String assetCode, String name, Integer scale, String symbol, Boolean enabled) {
        return checked(() -> {
            text(assetCode, 32, "assetCode");
            if (name != null) text(name, 64, "name");
            if (symbol != null) text(symbol, 16, "symbol");
            return runner.inTx(conn -> find(conn, assetCode, " FOR UPDATE").compose(asset -> {
                require(scale == null || scale == asset.scale(), "Registered asset scale cannot change");
                return query(conn, """
                        UPDATE ledger_asset SET name = COALESCE(?, name), symbol = COALESCE(?, symbol),
                            enabled = COALESCE(?, enabled), updated_at = ? WHERE asset_code = ?
                        """, name, symbol, enabled, now(), assetCode).compose(ignored -> find(conn, assetCode, ""));
            }));
        });
    }

    static Future<Asset> find(SqlClient conn, String assetCode, String lockingClause) {
        return first(conn, "SELECT * FROM ledger_asset WHERE asset_code = ?" + lockingClause, assetCode).map(row -> {
            if (row == null) throw error(LEDGER_ASSET_NOT_FOUND, "Asset does not exist: " + assetCode);
            return LedgerRows.asset(row);
        });
    }
}
