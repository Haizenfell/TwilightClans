package com.tclans.api;

import java.math.BigDecimal;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletionStage;

/** Read-only Bukkit service. Network work is asynchronous and must not be joined on the server thread. */
public interface ClansApi {
    record Member(UUID playerId,String name,String roleId,long joinedAt,long lastSeen){}
    record Role(String id,String name,int priority,Set<String> permissions,boolean owner){public Role{permissions=Set.copyOf(permissions);}}
    record ClanView(UUID clanId,String name,String tag,UUID ownerId,long version,String status,
                    BigDecimal xp,long areaLimit,Map<UUID,Member> members,Map<String,Role> roles) {
        public ClanView{members=Map.copyOf(members);roles=Map.copyOf(roles);}
    }
    CompletionStage<Optional<ClanView>> findClan(UUID clanId);
    CompletionStage<Optional<ClanView>> findPlayerClan(UUID playerId);
}
