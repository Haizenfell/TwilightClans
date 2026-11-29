package com.tclans.domain;

import java.math.*;
import java.util.*;

/** Whole PlayerPoints prices and global claim budget; earned XP retains exact fractional progress. */
public final class ClanSettings {
    private final Map<String,String> values;
    private final List<Clan.Role> roles;
    public ClanSettings(Map<String,String> values){this(values,defaultRoles());}
    public ClanSettings(Map<String,String> values,List<Clan.Role> roles){
        this.values=Map.copyOf(values);this.roles=List.copyOf(roles);
        if(maxMembers()<1||maxMembers()>50||nameLength()<1||nameLength()>64||tagLength()<1||tagLength()>64
                ||baseArea()<1||areaIncrement()<1||creationCost()<1||tagCost()<1||areaPrice()<1
                ||inviteMillis()<1||inviteCooldownMillis()<0||inactiveMillis()<1||antiFarmResetMillis()<1)
            throw new IllegalArgumentException("Invalid clan settings");
        if(roles.stream().filter(Clan.Role::owner).count()!=1||roles.stream().noneMatch(r->!r.owner())
                ||roles.stream().map(Clan.Role::id).distinct().count()!=roles.size()
                ||roles.stream().anyMatch(r->r.id()==null||!r.id().matches("[a-z0-9_-]{1,32}")||r.name()==null||r.name().isBlank()
                ||r.owner()!=r.id().equals("owner")))throw new IllegalArgumentException("Invalid role templates");
        for(BigDecimal amount:List.of(startingXp(),pvpXp(),harvestXp()))if(amount.signum()<0)throw new IllegalArgumentException("Negative XP");
        antiFarmCooldowns();
    }
    public static ClanSettings defaults(){return new ClanSettings(Map.of());}
    public int maxMembers(){return integer("max-members",50);}
    public int nameLength(){return integer("name-length",12);}
    public int tagLength(){return integer("tag-length",12);}
    public int creationCost(){return integer("creation-cost",100);}
    public int tagCost(){return integer("tag-cost",25);}
    public int areaPrice(){return integer("area-price",10);}
    public long baseArea(){return number("base-area",5000);}
    public long areaIncrement(){return number("area-increment",150);}
    public boolean areaPurchaseEnabled(){return Boolean.parseBoolean(values.getOrDefault("area-purchase-enabled","true"));}
    public BigDecimal startingXp(){return decimal("starting-xp","150");}
    public BigDecimal pvpXp(){return decimal("pvp-xp","0.1");}
    public BigDecimal harvestXp(){return decimal("harvest-xp","0.002");}
    public long inviteMillis(){return Math.multiplyExact(number("invite-seconds",900),1000L);}
    public long inviteCooldownMillis(){return Math.multiplyExact(number("invite-cooldown-seconds",15),1000L);}
    public long inactiveMillis(){return Math.multiplyExact(number("inactive-days",30),86400000L);}
    public long antiFarmResetMillis(){return Math.multiplyExact(number("antifarm-reset-hours",24),3600000L);}
    public List<Long> antiFarmCooldowns(){
        return Arrays.stream(values.getOrDefault("antifarm-minutes","10,20,30,60,180").split(",")).map(String::trim).map(Long::parseLong)
                .peek(v->{if(v<1)throw new IllegalArgumentException("Invalid cooldown");}).map(v->Math.multiplyExact(v,60000L)).toList();
    }
    public List<Clan.Role> roles(){return roles;}
    private int integer(String key,int fallback){return Integer.parseInt(values.getOrDefault(key,Integer.toString(fallback)));}
    private long number(String key,long fallback){return Long.parseLong(values.getOrDefault(key,Long.toString(fallback)));}
    private BigDecimal decimal(String key,String fallback){
        String input=values.getOrDefault(key,fallback);if(input.length()>100)throw new IllegalArgumentException("Oversized "+key);
        BigDecimal value=new BigDecimal(input);
        if(value.scale()<-65||value.scale()>3||(long)value.precision()-value.scale()>62)throw new IllegalArgumentException("Oversized "+key);
        return value.setScale(3,RoundingMode.UNNECESSARY);
    }
    public static List<Clan.Role> defaultRoles(){return List.of(
            new Clan.Role("owner","Owner",1000,EnumSet.allOf(ClanPermission.class),true),
            new Clan.Role("moderator","Moderator",100,EnumSet.of(ClanPermission.INVITE,ClanPermission.KICK,ClanPermission.ASSIGN_ROLE),false),
            new Clan.Role("member","Member",0,Set.of(),false));}
}
