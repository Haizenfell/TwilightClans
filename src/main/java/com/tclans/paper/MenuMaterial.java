package com.tclans.paper;

import com.destroystokyo.paper.profile.ProfileProperty;
import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import com.google.gson.JsonObject;
import com.google.gson.JsonPrimitive;
import com.google.gson.Strictness;
import org.bukkit.Bukkit;
import org.bukkit.Material;
import org.bukkit.inventory.ItemStack;
import org.bukkit.inventory.meta.SkullMeta;

import java.net.URI;
import java.nio.ByteBuffer;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.StandardCharsets;
import java.util.Base64;
import java.util.UUID;

/** Validated, locally constructed menu icons. Does not resolve profiles or download textures. */
final class MenuMaterial {
    enum Kind { STATIC,PLAYER,CLAN_MEMBERS }
    record Spec(Kind kind,ItemStack prototype,String target) {}
    private static final String BASEHEAD="basehead-";
    private static final int MAX_TEXTURE_LENGTH=16384;
    private static final Gson JSON=new GsonBuilder().setStrictness(Strictness.STRICT).create();
    private MenuMaterial(){}

    static ItemStack parse(String value,String path){return compile(value,path).prototype().clone();}

    static Spec compile(String value,String path){
        try{
            if(value==null)throw invalid(path);
            String material=value.strip();
            if(material.equalsIgnoreCase("head-clan_members"))
                return new Spec(Kind.CLAN_MEMBERS,new ItemStack(Material.PLAYER_HEAD),"");
            if(material.regionMatches(true,0,"head-",0,5)){
                String target=material.substring(5);
                if(!validTarget(target))throw invalid(path);
                return new Spec(Kind.PLAYER,new ItemStack(Material.PLAYER_HEAD),target);
            }
            if(!material.regionMatches(true,0,BASEHEAD,0,BASEHEAD.length())){
                Material type=Material.matchMaterial(material);
                if(type==null||type.isAir()||!type.isItem())throw invalid(path);
                return new Spec(Kind.STATIC,new ItemStack(type),"");
            }
            String encoded=material.substring(BASEHEAD.length());
            if(encoded.isEmpty()||encoded.length()>MAX_TEXTURE_LENGTH)throw invalid(path);
            byte[] bytes=Base64.getDecoder().decode(encoded);
            String decoded=StandardCharsets.UTF_8.newDecoder().decode(ByteBuffer.wrap(bytes)).toString();
            JsonObject root=JSON.fromJson(decoded,JsonObject.class);
            if(root==null||!root.has("textures")||!root.get("textures").isJsonObject())throw invalid(path);
            JsonObject textures=root.getAsJsonObject("textures");
            if(!textures.has("SKIN")||!textures.get("SKIN").isJsonObject())throw invalid(path);
            JsonObject skin=textures.getAsJsonObject("SKIN");
            if(!skin.has("url")||!(skin.get("url") instanceof JsonPrimitive url)||!url.isString())throw invalid(path);
            URI uri=URI.create(url.getAsString());
            if(!("http".equalsIgnoreCase(uri.getScheme())||"https".equalsIgnoreCase(uri.getScheme()))
                    ||!"textures.minecraft.net".equalsIgnoreCase(uri.getHost())||uri.getRawUserInfo()!=null
                    ||uri.getPort()!=-1||uri.getRawQuery()!=null||uri.getRawFragment()!=null
                    ||uri.getRawPath()==null||!uri.getRawPath().matches("/texture/[0-9a-fA-F]{1,64}"))throw invalid(path);

            ItemStack item=new ItemStack(Material.PLAYER_HEAD);
            SkullMeta meta=(SkullMeta)item.getItemMeta();
            UUID identity=UUID.nameUUIDFromBytes(("TwilightClans:menu:"+encoded).getBytes(StandardCharsets.UTF_8));
            var profile=Bukkit.createProfileExact(identity,"TwilightMenu");
            profile.clearProperties();
            profile.setProperty(new ProfileProperty("textures",encoded));
            meta.setPlayerProfile(profile);
            item.setItemMeta(meta);
            return new Spec(Kind.STATIC,item,"");
        }catch(RuntimeException|CharacterCodingException failure){throw invalid(path);}
    }
    private static boolean validTarget(String target){
        return target.matches("[A-Za-z0-9_]{1,16}")
                ||target.matches("[0-9a-fA-F]{8}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{12}")
                ||target.equals("{player}")||target.equals("{member-name}")||target.equals("{member-uuid}")
                ||target.length()<=256&&target.matches("%[A-Za-z0-9_:.-]+%");
    }
    private static IllegalArgumentException invalid(String path){
        return new IllegalArgumentException("menus/: Invalid material at "+path);
    }
}
