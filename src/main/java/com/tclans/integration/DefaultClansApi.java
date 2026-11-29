package com.tclans.integration;

import com.tclans.api.ClansApi;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.function.Function;

public final class DefaultClansApi implements ClansApi,AutoCloseable {
    private final Function<UUID,CompletionStage<Optional<ClanView>>> clans;
    private final Function<UUID,CompletionStage<Optional<ClanView>>> players;
    private volatile boolean open=true;
    public DefaultClansApi(Function<UUID,CompletionStage<Optional<ClanView>>> clans,
                           Function<UUID,CompletionStage<Optional<ClanView>>> players) {
        this.clans=Objects.requireNonNull(clans);this.players=Objects.requireNonNull(players);
    }
    @Override public CompletionStage<Optional<ClanView>> findClan(UUID id){Objects.requireNonNull(id);return open?clans.apply(id):stopped();}
    @Override public CompletionStage<Optional<ClanView>> findPlayerClan(UUID id){Objects.requireNonNull(id);return open?players.apply(id):stopped();}
    private static <T> CompletionStage<T> stopped(){return CompletableFuture.failedFuture(new IllegalStateException("TwilightClans service is stopped"));}
    @Override public void close(){open=false;}
}
