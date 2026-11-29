package com.tclans.integration;

import com.tclans.TwilightClans;
import com.tclans.domain.Clan;
import com.tclans.domain.ClanException;
import com.tclans.domain.ClanPermission;
import com.twilight.claims.api.ClaimBounds;
import com.twilight.claims.api.network.NetworkClanProvider;

import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.CompletionStage;

final class ClanDirectory implements NetworkClanProvider {
    private final TwilightClans plugin;

    ClanDirectory(TwilightClans plugin) {
        this.plugin = plugin;
    }

    @Override public String serverId() { return plugin.nodeId(); }

    @Override public CompletionStage<Optional<Entry>> findVisible(UUID actor) {
        return plugin.work().submit(() -> {
            requireReady();
            return plugin.service().findPlayerClan(actor)
                    .filter(clan -> clan.status() == Clan.Status.ACTIVE && clan.permits(actor, ClanPermission.MANAGE_CLAIM))
                    .flatMap(clan -> clan.claim().map(link -> new Entry(clan.id(), link.id(), clan.version(),
                            clan.owner(), clan.members().get(clan.owner()).name(), clan.name(), link.nodeId(), link.worldId(),
                            clan.integrations().getOrDefault("claim.world-name", link.worldId().toString()),
                            plugin.json.fromJson(link.boundsJson(), ClaimBounds.class), link.state().name())));
        });
    }

    @Override public CompletionStage<String> requestDeletion(UUID operation, UUID actor, Entry expected) {
        return plugin.work().submit(() -> {
            try {
                requireReady();
                var result = plugin.service().requestClaimDeletion(operation, actor, expected.clan(), expected.region(), expected.revision());
                plugin.changed(result.clan());
                return "PENDING";
            } catch (ClanException rejection) {
                return rejection.code();
            }
        });
    }

    private void requireReady() {
        if (!plugin.acceptingActions() || !plugin.trusted()) throw new ClanException("CLAIM_NOT_VERIFIED");
    }
}
