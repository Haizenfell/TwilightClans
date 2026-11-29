package com.tclans.domain;

import com.google.gson.Gson;
import com.google.gson.JsonParser;
import java.util.Map;
import java.util.UUID;

/** A clan home must remain inside the one ACTIVE network claim on its actual host node. */
public final class ClanHomePolicy {
    private static final Gson JSON=new Gson();
    private record Position(UUID worldId,double x,double y,double z) {}
    private record Bounds(int minX,int minY,int minZ,int maxX,int maxY,int maxZ) {}
    private ClanHomePolicy(){}
    public static void requireInside(Map<String,String> integrations) {
        String home=integrations.get("home.position");if(home==null)return;
        ClaimLink link=ClaimLink.from(integrations).orElseThrow(()->new ClanException("HOME_REQUIRES_CLAIM"));
        if(link.state()!=ClaimLink.State.ACTIVE)throw new ClanException("HOME_REQUIRES_CLAIM");
        if(!link.nodeId().equals(integrations.get("home.node")))throw new ClanException("HOME_CLAIM_SERVER");
        try {
            if(!JsonParser.parseString(home).getAsJsonObject().keySet().containsAll(java.util.Set.of("worldId","x","y","z")))throw new ClanException("HOME_OUTSIDE_CLAIM");
            Position position=JSON.fromJson(home,Position.class);Bounds bounds=JSON.fromJson(link.boundsJson(),Bounds.class);
            if(position==null||bounds==null||!link.worldId().equals(position.worldId())
                    ||!inside(position.x(),bounds.minX(),bounds.maxX())||!inside(position.y(),bounds.minY(),bounds.maxY())
                    ||!inside(position.z(),bounds.minZ(),bounds.maxZ()))throw new ClanException("HOME_OUTSIDE_CLAIM");
        }catch(ClanException denied){throw denied;}
        catch(RuntimeException invalid){throw new ClanException("HOME_OUTSIDE_CLAIM",invalid);}
    }
    private static boolean inside(double coordinate,int min,int max){return Double.isFinite(coordinate)&&coordinate>=min&&coordinate<(double)max+1;}
    public static boolean valid(Map<String,String> integrations){
        if(!integrations.containsKey("home.position"))return false;
        try{requireInside(integrations);return true;}catch(RuntimeException denied){return false;}
    }
    public static void validateChange(Map<String,String> integrations){requireInside(integrations);}
}
