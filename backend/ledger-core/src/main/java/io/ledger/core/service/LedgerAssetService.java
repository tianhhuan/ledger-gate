package io.ledger.core.service;

import io.ledger.core.command.RegisterAssetCommand;
import io.ledger.core.model.Asset;
import io.vertx.core.Future;
import java.util.List;

public interface LedgerAssetService {
    Future<Asset> registerAsset(RegisterAssetCommand command);
    Future<Asset> registerAsset(RegisterAssetCommand command, boolean enabled);
    Future<Asset> updateAsset(String assetCode, String name, Integer scale, String symbol, Boolean enabled);
    Future<Asset> getAsset(String assetCode);
    Future<List<Asset>> listAssets(Boolean enabled);
    Future<Asset> setAssetEnabled(String assetCode, boolean enabled);
}
