package com.tclans.paper;

import java.util.*;
import java.util.function.Predicate;

/** Bukkit access is independent of the clan role checked by the authoritative domain service. */
public final class CommandPermissions {
    public static final String PREFIX="twilight.clans.";
    private static final Map<String,String> ROOTS=Map.ofEntries(
            Map.entry("create","create"),Map.entry("invite","invite"),Map.entry("revoke","revoke"),
            Map.entry("accept","accept"),Map.entry("decline","decline"),Map.entry("members","members"),
            Map.entry("permissions","permissions"),Map.entry("roles","roles"),Map.entry("role","roles"),
            Map.entry("leave","leave"),Map.entry("kick","kick"),
            Map.entry("transferowner","transferowner"),Map.entry("rename","rename"),Map.entry("tag","tag"),
            Map.entry("pvp","pvp"),Map.entry("top","top"),Map.entry("disband","disband"),
            Map.entry("home","home"),Map.entry("claim","claim"),Map.entry("admin","admin"),Map.entry("debug","admin"),Map.entry("open","admin"),Map.entry("reload","reload"));
    public static final List<String> COMMANDS=List.of("help","create","invite","revoke","accept","decline",
            "members","permissions","roles","role","leave","kick","transferowner","rename","tag",
            "pvp","top","disband","home","claim","cancel","admin","debug","open","reload");
    private static final Map<String,List<String>> CHILDREN=Map.of(
            "role",List.of("set","create","delete","grant","revoke","rename","priority"),
            "home",List.of("go","set","delete","status"),
            "claim",List.of("info","create","delete","buy","show"),
            "admin",List.of("status","rename","tag","delete"),
            "debug",List.of("on","off","status","events"));
    private CommandPermissions(){}
    public static String canonical(String name){
        return name.toLowerCase(Locale.ROOT);
    }
    public static List<String> children(String root){return CHILDREN.getOrDefault(canonical(root),List.of());}
    public static String required(String... args){
        if(args.length==0)return PREFIX+"use";
        String root=canonical(args[0]),suffix=ROOTS.getOrDefault(root,"use");
        String child=args.length>1?args[1].toLowerCase(Locale.ROOT):"";
        suffix=switch(root){
            case "role"->child.isEmpty()?"roles":child.equals("set")?"roles.assign":"roles.edit";
            case "home"->Set.of("set","delete","status").contains(child)?"home."+child:"home";
            case "claim"->children(root).contains(child)&&!child.equals("info")?"claim."+child:"claim";
            default->suffix;
        };
        return PREFIX+suffix;
    }
    /** A parent may be completed when the player has only one of its children. */
    public static boolean visibleRoot(String root,Predicate<String> permission){
        return permission.test(required(root))||children(root).stream().anyMatch(child->permission.test(required(root,child)));
    }
}
