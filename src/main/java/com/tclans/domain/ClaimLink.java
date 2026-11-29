package com.tclans.domain;

import com.google.gson.JsonParser;
import java.util.*;

/** Exactly one region lifetime may occupy a clan's network-wide slot. NONE is represented by no link. */
public record ClaimLink(UUID id,String nodeId,String serverId,UUID worldId,String regionKey,
                        String boundsJson,long area,State state) {
    public enum State { CREATING,ACTIVE,DELETING }
    public ClaimLink {
        Objects.requireNonNull(id);Objects.requireNonNull(nodeId);Objects.requireNonNull(serverId);
        Objects.requireNonNull(worldId);Objects.requireNonNull(regionKey);Objects.requireNonNull(state);
        if(nodeId.isBlank()||nodeId.length()>128||serverId.isBlank()||serverId.length()>128
                ||regionKey.length()>256||state==State.ACTIVE&&regionKey.isBlank())throw new IllegalArgumentException("Invalid claim binding");
        validateBounds(boundsJson,area);
    }
    public static void validateBounds(String json,long area) {
        if(json==null||json.length()>4096||area<1)throw new IllegalArgumentException("Invalid claim area");
        try {
            var b=JsonParser.parseString(json).getAsJsonObject();
            int minX=b.get("minX").getAsInt(),maxX=b.get("maxX").getAsInt();
            int minY=b.get("minY").getAsInt(),maxY=b.get("maxY").getAsInt();
            int minZ=b.get("minZ").getAsInt(),maxZ=b.get("maxZ").getAsInt();
            if(minX>maxX||minY>maxY||minZ>maxZ||Math.multiplyExact((long)maxX-minX+1,(long)maxZ-minZ+1)!=area)
                throw new IllegalArgumentException("Claim geometry does not match its occupied area");
        }catch(IllegalArgumentException invalid){throw invalid;}
        catch(RuntimeException invalid){throw new IllegalArgumentException("Invalid claim geometry",invalid);}
    }
    public static Optional<ClaimLink> from(Map<String,String> data) {
        if(!data.containsKey("claim.id")) {
            if(data.keySet().stream().anyMatch(k->k.startsWith("claim.")))throw new IllegalArgumentException("Incomplete claim binding");
            return Optional.empty();
        }
        return Optional.of(new ClaimLink(UUID.fromString(data.get("claim.id")),data.get("claim.node"),data.get("claim.server"),
                UUID.fromString(data.get("claim.world")),data.getOrDefault("claim.key",""),data.get("claim.bounds"),
                Long.parseLong(data.get("claim.area")),State.valueOf(data.get("claim.state"))));
    }
    public Map<String,String> metadata() {
        return Map.of("claim.id",id.toString(),"claim.node",nodeId,"claim.server",serverId,"claim.world",worldId.toString(),
                "claim.key",regionKey,"claim.bounds",boundsJson,"claim.area",Long.toString(area),"claim.state",state.name());
    }
}
