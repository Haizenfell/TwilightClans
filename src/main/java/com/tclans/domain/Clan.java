package com.tclans.domain;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.util.*;

/** Immutable network snapshot. Writes authorize against the current locked database row. */
public record Clan(UUID id,String name,String tag,UUID owner,long version,Status status,
                   boolean friendlyFire,BigDecimal xp,long areaLimit,Map<UUID,Member> members,
                   Map<String,Role> roles,Map<String,String> integrations) {
    static final String PVP_COOLDOWN_UNTIL="pvp.cooldown-until";
    public enum Status { ACTIVE,DELETING }
    public record Member(UUID id,String name,String role,long joinedAt,long lastSeen) {}
    public record Role(String id,String name,int priority,Set<ClanPermission> permissions,boolean owner) {
        public Role { permissions=Set.copyOf(permissions); }
    }
    public Clan {
        Objects.requireNonNull(id);Objects.requireNonNull(name);Objects.requireNonNull(tag);Objects.requireNonNull(owner);
        Objects.requireNonNull(status);Objects.requireNonNull(xp);
        members=Map.copyOf(members);roles=Map.copyOf(roles);integrations=Map.copyOf(integrations);
        if(xp.scale()<-65||xp.scale()>3||(long)xp.precision()-xp.scale()>62)throw new IllegalArgumentException("XP capacity exceeded");
        xp=xp.setScale(3,RoundingMode.UNNECESSARY);
        if(version<1||xp.signum()<0||areaLimit<0)throw new IllegalArgumentException("Invalid clan state");
        if(status==Status.ACTIVE&&(!members.containsKey(owner)||!members.get(owner).role().equals("owner")
                ||members.values().stream().filter(m->m.role().equals("owner")).count()!=1||!roles.containsKey("owner")))
            throw new IllegalArgumentException("An active clan requires exactly one owner and valid roles");
        if(status==Status.ACTIVE)for(Member member:members.values())if(!roles.containsKey(member.role()))throw new IllegalArgumentException("Invalid member role");
        ClaimLink.from(integrations);
    }
    public boolean permits(UUID player,ClanPermission permission) {
        Member member=members.get(player);
        if(status!=Status.ACTIVE||member==null)return false;
        Role role=roles.get(member.role());
        return owner.equals(player)||role!=null&&role.permissions().contains(permission);
    }
    /** Database epoch milliseconds. Older clan snapshots can toggle immediately. */
    public long friendlyFireCooldownUntil(){return Long.parseLong(integrations.getOrDefault(PVP_COOLDOWN_UNTIL,"0"));}
    public long friendlyFireCooldownSeconds(long nowMillis){
        return Math.max(0L,Math.ceilDiv(friendlyFireCooldownUntil()-nowMillis,1000L));
    }
    public static String formatCooldown(long seconds){return String.format(Locale.ROOT,"%d:%02d",seconds/60,seconds%60);}
    public Optional<ClaimLink> claim(){return ClaimLink.from(integrations);}
    public long usedArea(){return claim().map(ClaimLink::area).orElse(0L);}
    public long freeArea(){return Math.max(0,areaLimit-usedArea());}
    public java.math.BigInteger displayedXp(){return xp.toBigInteger();}
}
