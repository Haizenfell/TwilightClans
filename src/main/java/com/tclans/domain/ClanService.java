package com.tclans.domain;

import com.google.gson.Gson;
import com.google.gson.GsonBuilder;

import javax.sql.DataSource;
import java.math.*;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.sql.*;
import java.util.*;
import java.util.function.Function;

import static com.tclans.domain.ClanPermission.*;

/** Authoritative synchronous JDBC boundary. The Paper adapter must invoke this only on bounded workers. */
public final class ClanService {
    private static final long PVP_TOGGLE_COOLDOWN_MILLIS=java.time.Duration.ofMinutes(5).toMillis();
    public enum Action {
        INVITE, ACCEPT, DECLINE, REVOKE, LEAVE, KICK, SET_ROLE, PUT_ROLE, DELETE_ROLE,
        TRANSFER_OWNER, RENAME, TAG, TOGGLE_PVP, BUY_AREA,
        DISBAND, ADMIN_RENAME, ADMIN_TAG, ADMIN_DELETE
    }
    public record Command(UUID operationId, UUID actor, UUID clanId, Action action, UUID target,
                          String value, BigDecimal amount, boolean administrator) {}
    public record Result(Clan clan, String code, String detail, UUID operationId) {}
    public record PlayerNotice(UUID player, UUID session, String messageKey, String clan, String actor) {}
    private record StoredResult(UUID clanId, String code, String detail, long version) {}
    private final DataSource source;
    private final ClanSettings settings;
    private final Gson json = new GsonBuilder().disableHtmlEscaping().create();

    public ClanService(DataSource source, ClanSettings settings) {
        this.source = Objects.requireNonNull(source); this.settings = Objects.requireNonNull(settings);
        settings.antiFarmCooldowns();
    }
    public ClanSettings settings() { return settings; }
    public DataSource dataSource() { return source; }
    public Optional<Clan> findClan(UUID clan) { return read(c -> Optional.ofNullable(load(c, clan, false))); }
    public Optional<Clan> findPlayerClan(UUID player) { return read(c -> {
        try(PreparedStatement p=statement(c,"SELECT c.payload FROM tc_members m JOIN tc_clans c ON c.id=m.clan_uuid WHERE m.player_uuid=? AND c.status='ACTIVE'",player);ResultSet rs=p.executeQuery()) {
            return rs.next()?Optional.of(decode(rs.getString(1))):Optional.empty();
        }
    }); }
    public Optional<Clan> findByName(String name) { return read(c -> {
        try (PreparedStatement p = statement(c,"SELECT payload FROM tc_clans WHERE name_key=? AND status='ACTIVE'",TextRules.normalizedName(name));
             ResultSet rs = p.executeQuery()) { return rs.next() ? Optional.of(decode(rs.getString(1))) : Optional.empty(); }
    }); }
    public List<Clan> top(int limit) {
        if (limit < 1 || limit > 100) throw new IllegalArgumentException("limit 1..100");
        return read(c -> {
            List<Clan> result = new ArrayList<>();
            try (PreparedStatement p = statement(c,"SELECT payload FROM tc_clans WHERE status='ACTIVE' ORDER BY xp DESC,id ASC LIMIT ?",limit);
                 ResultSet rs = p.executeQuery()) { while (rs.next()) result.add(decode(rs.getString(1))); }
            return List.copyOf(result);
        });
    }

    public Result createClan(UUID operationId,UUID actor,String actorName,String name,String tag) {
        Objects.requireNonNull(actor);Objects.requireNonNull(actorName);
        if(actorName.isBlank()||actorName.length()>16||actorName.codePoints().anyMatch(Character::isISOControl))throw error("INVALID_PLAYER_NAME");
        String validName=TextRules.name(name,settings.nameLength()),validTag=TextRules.tag(tag,settings.tagLength());
        return transaction(operationId,fingerprint(List.of("CREATE",actor,actorName,validName,validTag)),(c,now)->{
            playerGuard(c,actor);if(memberClan(c,actor)!=null)throw error("ALREADY_MEMBER");
            UUID id=UUID.nameUUIDFromBytes((operationId+":clan").getBytes(StandardCharsets.UTF_8));
            assertNameAvailable(c,validName,id);
            Map<String,Clan.Role> roles=new HashMap<>();settings.roles().forEach(role->roles.put(role.id(),role));
            Clan clan=new Clan(id,validName,validTag,actor,1,Clan.Status.ACTIVE,false,settings.startingXp(),settings.baseArea(),
                    Map.of(actor,new Clan.Member(actor,actorName,"owner",now,now)),roles,Map.of());
            save(c,null,clan,now);update(c,"DELETE FROM tc_invitations WHERE player_uuid=?",actor);
            return new Result(clan,"CREATED","",operationId);
        });
    }

    public Result mutate(Command command) {
        Objects.requireNonNull(command);Objects.requireNonNull(command.actor());Objects.requireNonNull(command.clanId());Objects.requireNonNull(command.action());
        return transaction(command.operationId(),fingerprint(command),(c,now)->{
            if(command.action()==Action.ACCEPT)playerGuard(c,command.actor());
            Clan before=required(c,command.clanId());Mutable state=new Mutable(before);boolean changed=true;
            String detail="";
            switch(command.action()) {
                case INVITE -> {
                    detail=invite(c,now,before,command);
                    queueNotice(c,now,before,command.target(),"invite-received",member(before,command.actor()).name(),now);
                }
                case ACCEPT -> accept(c,now,state,command.actor());
                case DECLINE -> {
                    UUID sender=invitationSender(c,now,before.id(),command.actor());
                    update(c,"DELETE FROM tc_invitations WHERE clan_uuid=? AND player_uuid=?",before.id(),command.actor());
                    queueNotice(c,now,before,sender,"invite-declined-notice",playerName(c,command.actor()),null);
                    changed=false;
                }
                case REVOKE -> {
                    permit(before,command.actor(),INVITE);
                    UUID target=needTarget(command);
                    if(update(c,"DELETE FROM tc_invitations WHERE clan_uuid=? AND player_uuid=? AND expires_at>?",before.id(),target,now)==0)
                        throw error("INVITE_EXPIRED");
                    detail=playerName(c,target);
                    queueNotice(c,now,before,target,"invite-revoked-notice",member(before,command.actor()).name(),null);
                }
                case LEAVE -> {member(before,command.actor());if(before.owner().equals(command.actor()))throw error("OWNER_CANNOT_LEAVE");state.members.remove(command.actor());}
                case KICK -> {
                    permit(before,command.actor(),KICK);UUID target=needTarget(command);lower(before,command.actor(),target);
                    if(before.permits(target,MANAGE_CLAIM))owner(before,command.actor());
                    state.members.remove(target);
                    queueNotice(c,now,before,target,"member-kicked-notice",member(before,command.actor()).name(),null);
                }
                case SET_ROLE -> {
                    assignRole(state,command);
                    if(!member(before,command.target()).role().equals(command.value()))
                        queueNotice(c,now,before,command.target(),"role-assigned-notice",member(before,command.actor()).name(),null);
                }
                case PUT_ROLE -> putRole(state,command);
                case DELETE_ROLE -> deleteRole(state,command);
                case TRANSFER_OWNER -> {
                    transferOwner(state,command.actor(),needTarget(command));
                    queueNotice(c,now,before,command.target(),"ownership-transferred-notice",member(before,command.actor()).name(),null);
                }
                case RENAME,ADMIN_RENAME -> {
                    if(command.action()==Action.ADMIN_RENAME)admin(command);else permit(before,command.actor(),RENAME);
                    state.name=TextRules.name(command.value(),settings.nameLength());assertNameAvailable(c,state.name,state.id);
                }
                case TAG,ADMIN_TAG -> {
                    if(command.action()==Action.ADMIN_TAG)admin(command);else owner(before,command.actor());
                    String tag=TextRules.tag(command.value(),settings.tagLength());
                    if(command.action()==Action.TAG&&tag.equals(before.tag()))throw error("TAG_UNCHANGED");
                    state.tag=tag;
                }
                case TOGGLE_PVP -> {
                    permit(before,command.actor(),TOGGLE_PVP);
                    // Read database time after the clan row lock so concurrent requests share one deadline.
                    long toggledAt=dbNow(c);
                    long remaining=before.friendlyFireCooldownSeconds(toggledAt);
                    if(remaining>0)return new Result(before,"PVP_TOGGLE_COOLDOWN",Long.toString(remaining),command.operationId());
                    state.friendlyFire=!state.friendlyFire;
                    state.integrations.put(Clan.PVP_COOLDOWN_UNTIL,Long.toString(Math.addExact(toggledAt,PVP_TOGGLE_COOLDOWN_MILLIS)));
                    String message=state.friendlyFire?"pvp-enabled":"pvp-disabled";
                    Clan.Member actor=member(before,command.actor());
                    // Queue the sender as well so their own changes arrive in order with other members' changes.
                    // A player can issue a command before their first presence registration finishes.
                    if(queueNotice(c,toggledAt,before,actor.id(),message,actor.name(),null)==0)detail=message;
                    update(c,"""
                            INSERT INTO tc_player_notices(server_id,player_uuid,session_uuid,message_key,clan_uuid,clan_name,actor_name,expires_at)
                            SELECT p.server_id,p.player_uuid,p.session_uuid,?,m.clan_uuid,?,?,?
                            FROM tc_members m JOIN tc_presence p ON p.player_uuid=m.player_uuid
                            WHERE m.clan_uuid=? AND m.player_uuid<>? AND p.expires_at>?
                            """,message,before.name(),actor.name(),toggledAt+60_000L,before.id(),actor.id(),toggledAt);
                }
                case BUY_AREA -> {
                    member(before,command.actor());if(!settings.areaPurchaseEnabled())throw error("FEATURE_NOT_CONFIGURED");
                    BigDecimal count=positiveInteger(command.amount()==null?BigDecimal.ONE:command.amount());
                    state.areaLimit=Math.addExact(state.areaLimit,Math.multiplyExact(settings.areaIncrement(),count.longValueExact()));
                }
                case DISBAND,ADMIN_DELETE -> {
                    if(command.action()==Action.ADMIN_DELETE)admin(command);else owner(before,command.actor());
                    state.status=Clan.Status.DELETING;state.areaLimit=0;state.xp=BigDecimal.ZERO;
                    before.claim().ifPresent(link->state.integrations.put("claim.state",ClaimLink.State.DELETING.name()));
                    state.integrations.keySet().removeIf(key->key.startsWith("home."));state.members.clear();state.roles.clear();
                    update(c,"DELETE FROM tc_invitations WHERE clan_uuid=?",state.id);
                }
            }
            if(!changed)return new Result(before,"OK","",command.operationId());
            Clan after=state.freeze(Math.addExact(before.version(),1));save(c,before,after,now);
            return new Result(after,"OK",detail,command.operationId());
        });
    }

    private String invite(Connection c,long now,Clan clan,Command command) throws SQLException {
        permit(clan,command.actor(),INVITE); UUID target=needTarget(command);
        if (memberClan(c,target)!=null) throw error("ALREADY_MEMBER");
        if (clan.members().size()>=settings.maxMembers()) throw error("CLAN_FULL");
        String name;
        try(PreparedStatement p=statement(c,"SELECT player_name FROM tc_presence WHERE player_uuid=? AND expires_at>?",target,now);ResultSet rs=p.executeQuery()) {
            if(!rs.next()) throw error("TARGET_OFFLINE");
            name=rs.getString(1);
        }
        try(PreparedStatement p=statement(c,"SELECT created_at FROM tc_invitations WHERE clan_uuid=? AND player_uuid=?",clan.id(),target);ResultSet rs=p.executeQuery()) {
            if(rs.next() && now-rs.getLong(1)<settings.inviteCooldownMillis()) throw error("INVITE_COOLDOWN");
        }
        update(c,"INSERT INTO tc_invitations(clan_uuid,player_uuid,sender_uuid,created_at,expires_at) VALUES(?,?,?,?,?) ON DUPLICATE KEY UPDATE sender_uuid=VALUES(sender_uuid),created_at=VALUES(created_at),expires_at=VALUES(expires_at)",
                clan.id(),target,command.actor(),now,Math.addExact(now,settings.inviteMillis()));
        // A reissue supersedes an unread prompt, even with zero cooldown within the same millisecond.
        update(c,"DELETE FROM tc_player_notices WHERE clan_uuid=? AND player_uuid=? AND message_key='invite-received'",clan.id(),target);
        return name;
    }

    private void accept(Connection c,long now,Mutable state,UUID player) throws SQLException {
        if(memberClan(c,player)!=null) throw error("ALREADY_MEMBER");
        if(state.members.size()>=settings.maxMembers()) throw error("CLAN_FULL");
        UUID sender=invitationSender(c,now,state.id,player);
        Clan before=state.freeze(state.version);
        if(!before.permits(sender,INVITE))throw error("INVITE_EXPIRED");
        String name=playerName(c,player);
        state.members.put(player,new Clan.Member(player,name,defaultRole(state),now,now));
        update(c,"DELETE FROM tc_invitations WHERE player_uuid=?",player);
        queueNotice(c,now,before,sender,"invite-accepted-notice",name,null);
    }

    private static UUID invitationSender(Connection c,long now,UUID clan,UUID player)throws SQLException {
        try(var p=statement(c,"SELECT sender_uuid FROM tc_invitations WHERE clan_uuid=? AND player_uuid=? AND expires_at>? FOR UPDATE",clan,player,now);
            var rows=p.executeQuery()) {
            if(!rows.next())throw error("INVITE_EXPIRED");
            return UUID.fromString(rows.getString(1));
        }
    }

    private static String playerName(Connection c,UUID player)throws SQLException {
        try(var p=statement(c,"SELECT player_name FROM tc_presence WHERE player_uuid=?",player);var rows=p.executeQuery()) {
            return rows.next()?rows.getString(1):player.toString();
        }
    }

    /** Store the recipient's live session in the same SQL transaction as the action. */
    private static int queueNotice(Connection c,long now,Clan clan,UUID recipient,String key,String actor,Long invitationCreatedAt)throws SQLException {
        return update(c,"""
                INSERT INTO tc_player_notices(server_id,player_uuid,session_uuid,message_key,clan_uuid,clan_name,actor_name,invitation_created_at,expires_at)
                SELECT server_id,player_uuid,session_uuid,?,?,?,?,?,? FROM tc_presence WHERE player_uuid=? AND expires_at>?
                """,key,clan.id(),clan.name(),actor,invitationCreatedAt,now+60_000L,recipient,now);
    }

    /** Claim one ordered batch atomically. A retry cannot redeliver a claimed chat notice. */
    public List<PlayerNotice> takePlayerNotices(String server) {
        return read(c->{
            List<PlayerNotice> notices=new ArrayList<>();
            long now=dbNow(c);
            try(var p=statement(c,"""
                    DELETE FROM tc_player_notices WHERE server_id=? ORDER BY id LIMIT 128
                    RETURNING player_uuid,session_uuid,message_key,clan_name,actor_name,
                    expires_at>? AND EXISTS (
                        SELECT 1 FROM tc_presence p WHERE p.player_uuid=tc_player_notices.player_uuid
                        AND p.session_uuid=tc_player_notices.session_uuid AND p.expires_at>?)
                    AND (invitation_created_at IS NULL OR EXISTS (
                        SELECT 1 FROM tc_invitations i WHERE i.clan_uuid=tc_player_notices.clan_uuid
                        AND i.player_uuid=tc_player_notices.player_uuid AND i.created_at=tc_player_notices.invitation_created_at
                        AND i.expires_at>?))
                    """,server,now,now,now);var rows=p.executeQuery()) {
                while(rows.next())if(rows.getBoolean(6))
                    notices.add(new PlayerNotice(UUID.fromString(rows.getString(1)),UUID.fromString(rows.getString(2)),
                            rows.getString(3),rows.getString(4),rows.getString(5)));
            }
            return List.copyOf(notices);
        });
    }

    private void assignRole(Mutable state,Command command) {
        Clan clan=state.freeze(state.version); permit(clan,command.actor(),ASSIGN_ROLE);
        UUID target=needTarget(command); Clan.Member targetMember=member(clan,target);
        Clan.Role role=state.roles.get(command.value());
        if(role==null || role.owner()) throw error("INVALID_ROLE");
        if(target.equals(state.owner)) throw error("OWNER_PROTECTED");
        if(!command.actor().equals(state.owner)) {
            if(role.permissions().contains(MANAGE_CLAIM)||clan.permits(target,MANAGE_CLAIM))throw error("OWNER_ONLY");
            lower(clan,command.actor(),target);
            if(role.priority()>=role(clan,command.actor()).priority()) throw error("ROLE_HIERARCHY");
        }
        state.members.put(target,new Clan.Member(target,targetMember.name(),role.id(),targetMember.joinedAt(),targetMember.lastSeen()));
    }
    private void putRole(Mutable state,Command command) {
        owner(state.freeze(state.version),command.actor());
        Clan.Role proposed;
        try { proposed=json.fromJson(command.value(),Clan.Role.class); } catch(RuntimeException e) { throw error("INVALID_ROLE"); }
        if(proposed==null || proposed.id()==null || !proposed.id().matches("[a-z0-9_-]{1,32}") || proposed.name()==null
                || proposed.name().isBlank() || proposed.name().length()>32 || proposed.priority()<-100000 || proposed.priority()>100000)
            throw error("INVALID_ROLE");
        if(proposed.id().equals("owner")) {
            Clan.Role original=state.roles.get("owner");
            state.roles.put("owner",new Clan.Role("owner",proposed.name(),original.priority(),original.permissions(),true));
        } else {
            if(proposed.owner() || proposed.priority()>=state.roles.get("owner").priority()) throw error("OWNER_PROTECTED");
            if(!state.roles.containsKey(proposed.id()) && state.roles.size()>=64) throw error("ROLE_LIMIT");
            state.roles.put(proposed.id(),proposed);
        }
    }
    private void deleteRole(Mutable state,Command command) {
        owner(state.freeze(state.version),command.actor());
        if("owner".equals(command.value()) || !state.roles.containsKey(command.value())) throw error("OWNER_PROTECTED");
        if(state.roles.size()<=2) throw error("LAST_ROLE");
        state.roles.remove(command.value()); String replacement=defaultRole(state);
        state.members.replaceAll((id,m)->m.role().equals(command.value())?new Clan.Member(id,m.name(),replacement,m.joinedAt(),m.lastSeen()):m);
    }
    private void transferOwner(Mutable state,UUID actor,UUID target) {
        Clan before=state.freeze(state.version); owner(before,actor); Clan.Member next=member(before,target);
        if(actor.equals(target)) throw error("ALREADY_OWNER");
        Clan.Member old=state.members.get(actor);
        state.members.put(actor,new Clan.Member(actor,old.name(),defaultRole(state),old.joinedAt(),old.lastSeen()));
        state.members.put(target,new Clan.Member(target,next.name(),"owner",next.joinedAt(),next.lastSeen())); state.owner=target;
    }

    public Result addHarvest(UUID batchId,UUID clanId,long plants) {
        if(plants<1) throw new IllegalArgumentException("positive plant count required");
        return transaction(batchId,fingerprint(List.of("HARVEST",clanId,plants)),(c,now)-> {
            Clan before=load(c,clanId,true);
            if(before==null || before.status()!=Clan.Status.ACTIVE) return new Result(before,"DELETED","",batchId);
            Mutable state=new Mutable(before);state.xp=state.xp.add(settings.harvestXp().multiply(BigDecimal.valueOf(plants)));
            Clan after=state.freeze(before.version()+1);save(c,before,after,now);return new Result(after,"OK","",batchId);
        });
    }

    /** One UUID per real death; anti-farm state is committed only when the exact two-clan transfer succeeds. */
    public Result transferPvpXp(UUID deathId,UUID killer,UUID victim) {
        return transaction(deathId,fingerprint(List.of("PVP",killer,victim)),(c,now)-> {
            UUID attacker=memberClan(c,killer),defender=memberClan(c,victim);
            if(attacker==null || defender==null || attacker.equals(defender)) return new Result(null,"NO_REWARD","",deathId);
            Map<UUID,Clan> locked=lockSorted(c,List.of(attacker,defender));Clan a=locked.get(attacker),b=locked.get(defender);
            if(!a.members().containsKey(killer)||!b.members().containsKey(victim)) return new Result(null,"NO_REWARD","",deathId);
            if(b.xp().compareTo(settings.pvpXp())<0) return new Result(b,"NO_REWARD","",deathId);
            int stage=0;long last=0,next=0;
            try(PreparedStatement p=statement(c,"SELECT last_reward,next_reward,stage FROM tc_antifarm WHERE attacker_clan=? AND victim_uuid=? FOR UPDATE",attacker,victim);ResultSet rs=p.executeQuery()) {
                if(rs.next()){last=rs.getLong(1);next=rs.getLong(2);stage=rs.getInt(3);}
            }
            if(now-last>=settings.antiFarmResetMillis()){stage=0;next=0;}
            if(now<next) return new Result(a,"PVP_COOLDOWN",""+next,deathId);
            List<Long> cooldown=settings.antiFarmCooldowns();long until=Math.addExact(now,cooldown.get(Math.min(stage,cooldown.size()-1)));
            update(c,"INSERT INTO tc_antifarm(attacker_clan,victim_uuid,last_reward,next_reward,stage) VALUES(?,?,?,?,?) ON DUPLICATE KEY UPDATE last_reward=VALUES(last_reward),next_reward=VALUES(next_reward),stage=VALUES(stage)",
                    attacker,victim,now,until,Math.min(stage+1,cooldown.size()-1));
            Mutable ma=new Mutable(a),mb=new Mutable(b);ma.xp=ma.xp.add(settings.pvpXp());mb.xp=mb.xp.subtract(settings.pvpXp());
            Clan afterA=ma.freeze(a.version()+1),afterB=mb.freeze(b.version()+1);save(c,a,afterA,now);save(c,b,afterB,now);
            return new Result(afterA,"OK","",deathId);
        });
    }

    /** Only home metadata is editable here; the global claim link has dedicated atomic methods. */
    public Result putIntegrations(UUID operationId,UUID actor,UUID clanId,long expectedVersion,Map<String,String> changes) {
        if(changes==null||changes.isEmpty()||changes.size()>2)throw error("INVALID_INTEGRATION_KEY");
        Map<String,String> stable=new TreeMap<>(changes);
        stable.forEach((key,value)->{if(!Set.of("home.node","home.position").contains(key)||value!=null&&value.length()>4096)throw error("INVALID_INTEGRATION_KEY");});
        return transaction(operationId,fingerprint(Arrays.asList("HOME",actor,clanId,expectedVersion,stable)),(c,now)->{
            Clan before=required(c,clanId);permit(before,actor,SET_HOME);if(before.version()!=expectedVersion)throw error("STALE_VERSION");
            Mutable state=new Mutable(before);stable.forEach((key,value)->{if(value==null)state.integrations.remove(key);else state.integrations.put(key,value);});
            if(!state.integrations.containsKey("home.position"))state.integrations.remove("home.node");
            ClanHomePolicy.requireInside(state.integrations);
            Clan after=state.freeze(before.version()+1);save(c,before,after,now);return new Result(after,"OK","",operationId);
        });
    }

    /** Called periodically with jitter; checked last network login, deterministic priority/join/UUID order. */
    public Result succession(UUID operationId,UUID clanId) {
        // Scheduled scans normally change nothing. Do not create a permanent idempotency receipt for each hourly read.
        Clan candidate=read(c->{
            Clan clan=load(c,clanId,false);if(clan==null||clan.status()!=Clan.Status.ACTIVE)throw error("CLAN_NOT_ACTIVE");
            long now=dbNow(c);Map<UUID,Long> activity=activity(c,clan,now);
            return now-activity.getOrDefault(clan.owner(),now)>=settings.inactiveMillis()
                    && clan.members().values().stream().anyMatch(m->!m.id().equals(clan.owner())&&now-activity.getOrDefault(m.id(),0L)<settings.inactiveMillis())?null:clan;
        });
        if(candidate!=null)return new Result(candidate,"NO_CHANGE","",operationId);
        return transaction(operationId,fingerprint(List.of("SUCCESSION",clanId)),(c,now)-> {
            Clan before=required(c,clanId);Map<UUID,Long> activity=activity(c,before,now);
            if(now-activity.getOrDefault(before.owner(),now)<settings.inactiveMillis()) return new Result(before,"NO_CHANGE","",operationId);
            Optional<Clan.Member> successor=before.members().values().stream().filter(m->!m.id().equals(before.owner())
                    && now-activity.getOrDefault(m.id(),0L)<settings.inactiveMillis())
                    .sorted(Comparator.<Clan.Member>comparingInt(m->before.roles().get(m.role()).priority()).reversed()
                            .thenComparingLong(Clan.Member::joinedAt).thenComparing(m->m.id().toString())).findFirst();
            if(successor.isEmpty()) return new Result(before,"NO_CHANGE","",operationId);
            Mutable state=new Mutable(before);transferOwner(state,before.owner(),successor.get().id());
            Clan after=state.freeze(before.version()+1);save(c,before,after,now);return new Result(after,"OK","",operationId);
        });
    }
    private Map<UUID,Long> activity(Connection c,Clan clan,long now)throws SQLException {
        Map<UUID,Long> activity=new HashMap<>();clan.members().values().forEach(member->activity.put(member.id(),member.lastSeen()));
        List<UUID> ids=List.copyOf(clan.members().keySet());if(ids.isEmpty())return activity;
        String slots=String.join(",",Collections.nCopies(ids.size(),"?"));
        try(PreparedStatement p=statement(c,"SELECT player_uuid,last_join_at,expires_at FROM tc_presence WHERE player_uuid IN ("+slots+")",ids.toArray());ResultSet rs=p.executeQuery()) {
            while(rs.next())activity.put(UUID.fromString(rs.getString(1)),rs.getLong(3)>now?now:rs.getLong(2));
        }
        return activity;
    }

    public List<UUID> activeClanIds(int offset,int limit) {return read(c->{
        if(offset<0 || limit<1 || limit>500) throw new IllegalArgumentException("invalid range");List<UUID>ids=new ArrayList<>();
        try(PreparedStatement p=statement(c,"SELECT id FROM tc_clans WHERE status='ACTIVE' ORDER BY id LIMIT ? OFFSET ?",limit,offset);ResultSet rs=p.executeQuery()) {
            while(rs.next())ids.add(UUID.fromString(rs.getString(1)));
        }return List.copyOf(ids);
    });}

    private <T>T read(SqlRead<T> work) {
        try(Connection c=source.getConnection()){return work.run(c);}catch(SQLException e){throw database(e);}
    }
    @FunctionalInterface private interface SqlRead<T>{T run(Connection c)throws SQLException;}
    @FunctionalInterface private interface Work{Result run(Connection c,long now)throws SQLException;}
    private Result transaction(UUID operationId,String fingerprint,Work work) {
        Objects.requireNonNull(operationId);
        for(int attempt=0;;attempt++) {
            try(Connection c=source.getConnection()) {
                c.setTransactionIsolation(Connection.TRANSACTION_READ_COMMITTED);c.setAutoCommit(false);boolean committing=false;
                try {
                    long now=dbNow(c);
                    int inserted=update(c,"INSERT IGNORE INTO tc_operations(operation_uuid,fingerprint,result,created_at) VALUES(?,?,NULL,?)",operationId,fingerprint,now);
                    if(inserted==0) {
                        try(PreparedStatement p=statement(c,"SELECT fingerprint,result FROM tc_operations WHERE operation_uuid=? FOR UPDATE",operationId);ResultSet rs=p.executeQuery()) {
                            if(!rs.next()||!fingerprint.equals(rs.getString(1)))throw error("OPERATION_CONFLICT");
                            StoredResult stored=json.fromJson(rs.getString(2),StoredResult.class);
                            if(stored==null)throw error("OPERATION_PENDING");
                            Clan clan=stored.clanId()==null?null:load(c,stored.clanId(),false);committing=true;c.commit();
                            return new Result(clan,stored.code(),stored.detail(),operationId);
                        }
                    }
                    Result result=work.run(c,now);Clan clan=result.clan();
                    if(result.code().equals("NO_CHANGE")) {
                        update(c,"DELETE FROM tc_operations WHERE operation_uuid=?",operationId);committing=true;c.commit();return result;
                    }
                    update(c,"UPDATE tc_operations SET result=? WHERE operation_uuid=?",json.toJson(new StoredResult(clan==null?null:clan.id(),result.code(),result.detail(),clan==null?0:clan.version())),operationId);
                    committing=true;c.commit();return result;
                } catch(SQLException e) {
                    try{c.rollback();}catch(SQLException rollback){e.addSuppressed(rollback);}
                    if(committing)throw new ClanException("DATABASE_COMMIT_UNKNOWN",e);throw e;
                } catch(RuntimeException e) {try{c.rollback();}catch(SQLException rollback){e.addSuppressed(rollback);}throw e;}
            } catch(SQLException e) {
                if(attempt<2 && (e.getErrorCode()==1213 || e.getErrorCode()==1205 || "40001".equals(e.getSQLState())))continue;
                throw database(e);
            }
        }
    }

    private Clan required(Connection c,UUID id)throws SQLException {
        Clan clan=load(c,id,true);if(clan==null||clan.status()!=Clan.Status.ACTIVE)throw error("CLAN_NOT_ACTIVE");return clan;
    }
    private Clan load(Connection c,UUID id,boolean lock)throws SQLException {
        try(PreparedStatement p=statement(c,"SELECT payload FROM tc_clans WHERE id=?"+(lock?" FOR UPDATE":""),id);ResultSet rs=p.executeQuery()) {
            return rs.next()?decode(rs.getString(1)):null;
        }
    }
    private Clan decode(String payload) { return json.fromJson(payload,Clan.class); }
    private Map<UUID,Clan> lockSorted(Connection c,Collection<UUID> ids)throws SQLException {
        Map<UUID,Clan> result=new HashMap<>();for(UUID id:ids.stream().distinct().sorted(Comparator.comparing(UUID::toString)).toList())result.put(id,required(c,id));return result;
    }
    private UUID memberClan(Connection c,UUID player)throws SQLException {
        try(PreparedStatement p=statement(c,"SELECT clan_uuid FROM tc_members WHERE player_uuid=?",player);ResultSet rs=p.executeQuery()) {return rs.next()?UUID.fromString(rs.getString(1)):null;}
    }
    private void save(Connection c,Clan before,Clan after,long now)throws SQLException {
        String nameKey=after.status()==Clan.Status.ACTIVE?TextRules.normalizedName(after.name()):null;
        ClaimLink link=after.claim().orElse(null);
        if(before==null)update(c,"INSERT INTO tc_clans(id,name_key,version,status,xp,area_limit,claim_node,claim_state,payload) VALUES(?,?,?,?,?,?,?,?,?)",after.id(),nameKey,after.version(),after.status(),after.xp(),after.areaLimit(),link==null?null:link.nodeId(),link==null?null:link.state(),json.toJson(after));
        else if(update(c,"UPDATE tc_clans SET name_key=?,version=?,status=?,xp=?,area_limit=?,claim_node=?,claim_state=?,payload=? WHERE id=? AND version=?",nameKey,after.version(),after.status(),after.xp(),after.areaLimit(),link==null?null:link.nodeId(),link==null?null:link.state(),json.toJson(after),after.id(),before.version())!=1)throw error("STALE_VERSION");
        Set<UUID> old=before==null?Set.of():before.members().keySet();Set<UUID> next=after.status()==Clan.Status.ACTIVE?after.members().keySet():Set.of();
        for(UUID id:old)if(!next.contains(id))update(c,"DELETE FROM tc_members WHERE player_uuid=? AND clan_uuid=?",id,after.id());
        for(UUID id:next)if(!old.contains(id))update(c,"INSERT INTO tc_members(player_uuid,clan_uuid) VALUES(?,?)",id,after.id());
        update(c,"INSERT INTO tc_outbox(event_id,event_type,clan_uuid,clan_version,created_at) VALUES(?,?,?,?,?)",UUID.randomUUID(),after.status()==Clan.Status.ACTIVE?"CHANGED":"DELETED",after.id(),after.version(),now);
    }
    private void assertNameAvailable(Connection c,String name,UUID except)throws SQLException {
        try(PreparedStatement p=statement(c,"SELECT id FROM tc_clans WHERE name_key=? AND id<>?",TextRules.normalizedName(name),except);ResultSet rs=p.executeQuery()) {if(rs.next())throw error("NAME_TAKEN");}
    }
    private static PreparedStatement statement(Connection c,String sql,Object...args)throws SQLException {
        PreparedStatement p=c.prepareStatement(sql);p.setQueryTimeout(8);
        for(int i=0;i<args.length;i++){Object v=args[i];p.setObject(i+1,v instanceof UUID||v instanceof Enum<?>?v.toString():v);}return p;
    }
    private static int update(Connection c,String sql,Object...args)throws SQLException {try(PreparedStatement p=statement(c,sql,args)){return p.executeUpdate();}}
    private static long dbNow(Connection c)throws SQLException {try(Statement s=c.createStatement()){s.setQueryTimeout(8);try(ResultSet rs=s.executeQuery("SELECT CAST(UNIX_TIMESTAMP(CURRENT_TIMESTAMP(3))*1000 AS SIGNED)")){rs.next();return rs.getLong(1);}}}
    private static ClanException database(SQLException e) {
        return new ClanException(e.getSQLState()!=null&&e.getSQLState().startsWith("23")?"CONFLICT":"DATABASE_UNAVAILABLE",e);
    }
    private static ClanException error(String code){return new ClanException(code);}
    private static UUID needTarget(Command command){if(command.target()==null)throw error("TARGET_REQUIRED");return command.target();}
    private static void admin(Command command){if(!command.administrator())throw error("NO_PERMISSION");}
    private static Clan.Member member(Clan clan,UUID player){Clan.Member m=clan.members().get(player);if(m==null)throw error("NOT_MEMBER");return m;}
    private static Clan.Role role(Clan clan,UUID player){Clan.Role r=clan.roles().get(member(clan,player).role());if(r==null)throw error("INVALID_ROLE");return r;}
    private static void permit(Clan clan,UUID player,ClanPermission permission){if(!clan.permits(player,permission))throw error("NO_PERMISSION");}
    private static void owner(Clan clan,UUID player){if(!clan.owner().equals(player))throw error("OWNER_ONLY");}
    private static void lower(Clan clan,UUID actor,UUID target){member(clan,target);if(clan.owner().equals(target)||actor.equals(target)||!clan.owner().equals(actor)&&role(clan,target).priority()>=role(clan,actor).priority())throw error("ROLE_HIERARCHY");}
    private static BigDecimal positiveInteger(BigDecimal value){if(value==null||value.signum()<=0||value.scale() < -60||value.scale()>8||(long)value.precision()-value.scale()>60)throw error("INVALID_AMOUNT");try{return value.setScale(0,RoundingMode.UNNECESSARY);}catch(ArithmeticException e){throw error("INVALID_AMOUNT");}}
    private static String defaultRole(Mutable state){return state.roles.values().stream().filter(r->!r.owner()).min(Comparator.comparingInt(Clan.Role::priority).thenComparing(Clan.Role::id)).orElseThrow(()->error("LAST_ROLE")).id();}
    private String fingerprint(Object value){try{return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(json.toJson(value).getBytes(StandardCharsets.UTF_8)));}catch(Exception e){throw new IllegalStateException(e);}}
    private static final class Mutable {
        final UUID id;UUID owner;final long version;String name,tag;Clan.Status status;boolean friendlyFire;BigDecimal xp;long areaLimit;
        final Map<UUID,Clan.Member> members=new HashMap<>();final Map<String,Clan.Role> roles=new HashMap<>();final Map<String,String> integrations=new HashMap<>();
        Mutable(Clan c){id=c.id();owner=c.owner();version=c.version();name=c.name();tag=c.tag();status=c.status();friendlyFire=c.friendlyFire();xp=c.xp();areaLimit=c.areaLimit();members.putAll(c.members());roles.putAll(c.roles());integrations.putAll(c.integrations());}
        Clan freeze(long version){return new Clan(id,name,tag,owner,version,status,friendlyFire,xp,areaLimit,members,roles,integrations);}
    }

    public Optional<UUID> findPlayerUUIDByName(String playerName) {
        if(playerName==null||!playerName.matches("[A-Za-z0-9_]{1,16}"))return Optional.empty();
        return read(c->{try(PreparedStatement p=statement(c,"SELECT player_uuid FROM tc_presence WHERE LOWER(player_name)=LOWER(?) ORDER BY last_join_at DESC LIMIT 1",playerName);ResultSet rs=p.executeQuery()) {
            return rs.next()?Optional.of(UUID.fromString(rs.getString(1))):Optional.empty();
        }});
    }
    public List<UUID> invitations(UUID player) {return read(c->{
        List<UUID> clans=new ArrayList<>();long now=dbNow(c);
        try(PreparedStatement p=statement(c,"SELECT i.clan_uuid FROM tc_invitations i JOIN tc_clans c ON c.id=i.clan_uuid WHERE i.player_uuid=? AND i.expires_at>? AND c.status='ACTIVE' ORDER BY i.created_at DESC LIMIT 100",player,now);ResultSet rs=p.executeQuery()) {
            while(rs.next())clans.add(UUID.fromString(rs.getString(1)));
        }return List.copyOf(clans);
    });}

    public Result reserveClaim(UUID operationId,UUID actor,UUID clanId,String nodeId,String serverId,
                               UUID worldId,String boundsJson,long area) {
        return reserveClaim(operationId, actor, clanId, nodeId, serverId, worldId, boundsJson, area, null);
    }

    public Result reserveClaim(UUID operationId, UUID actor, UUID clanId, String nodeId, String serverId,
                               UUID worldId, String boundsJson, long area, String worldName) {
        ClaimLink reserved=new ClaimLink(operationId,nodeId,serverId,worldId,"",boundsJson,area,ClaimLink.State.CREATING);
        return transaction(operationId,fingerprint(List.of("CLAIM_RESERVE",actor,clanId,reserved)),(c,now)->{
            Clan before=required(c,clanId);permit(before,actor,MANAGE_CLAIM);
            if(before.claim().isPresent())throw error("CLAIM_ALREADY_EXISTS");
            if(area>before.areaLimit())throw error("AREA_LIMIT");
            Mutable state=new Mutable(before);state.integrations.putAll(reserved.metadata());
            if (worldName != null) state.integrations.put("claim.world-name", worldName);
            Clan after=state.freeze(before.version()+1);save(c,before,after,now);
            return new Result(after,"CLAIM_RESERVED",operationId.toString(),operationId);
        });
    }

    /** Host confirmation only. A late create callback cannot resurrect a deleted or replaced lifetime. */
    public Result activateClaim(UUID clanId,UUID claimId,String regionKey,String boundsJson,long area) {
        return sqlTransaction(c->{
            Clan before=load(c,clanId,true);ClaimLink link=linked(before,claimId);
            if(link==null||before.status()!=Clan.Status.ACTIVE||link.state()==ClaimLink.State.DELETING)return new Result(before,"NO_CHANGE","",claimId);
            if(link.state()==ClaimLink.State.ACTIVE) {
                if(!link.regionKey().equals(regionKey))throw error("CLAIM_ID_CONFLICT");
                return new Result(before,"NO_CHANGE","",claimId);
            }
            if(area>before.areaLimit())throw error("AREA_LIMIT");
            ClaimLink confirmed=new ClaimLink(link.id(),link.nodeId(),link.serverId(),link.worldId(),regionKey,boundsJson,area,ClaimLink.State.ACTIVE);
            Mutable state=new Mutable(before);state.integrations.putAll(confirmed.metadata());
            Clan after=state.freeze(before.version()+1);save(c,before,after,dbNow(c));
            return new Result(after,"CLAIM_ACTIVE",regionKey,claimId);
        });
    }

    public Result requestClaimDeletion(UUID operationId,UUID actor,UUID clanId) {
        return requestClaimDeletion(operationId,actor,clanId,null);
    }
    public Result requestClaimDeletion(UUID operationId,UUID actor,UUID clanId,UUID expectedClaimId) {
        return requestClaimDeletion(operationId, actor, clanId, expectedClaimId, null);
    }
    public Result requestClaimDeletion(UUID operationId, UUID actor, UUID clanId, UUID expectedClaimId, Long expectedRevision) {
        var identity = expectedRevision == null ? Arrays.asList("CLAIM_DELETE", actor, clanId, expectedClaimId)
                : Arrays.asList("CLAIM_DELETE", actor, clanId, expectedClaimId, expectedRevision);
        return transaction(operationId,fingerprint(identity),(c,now)->{
            Clan before=required(c,clanId);permit(before,actor,MANAGE_CLAIM);
            ClaimLink link=before.claim().orElseThrow(()->error("CLAIM_NOT_SET"));
            if(expectedClaimId!=null&&!expectedClaimId.equals(link.id()))throw error("STALE_VERSION");
            if (expectedRevision != null && (before.version() != expectedRevision || link.state() != ClaimLink.State.ACTIVE))
                throw error("STALE_VERSION");
            if(link.state()==ClaimLink.State.DELETING)return new Result(before,"CLAIM_DELETION_REQUESTED",link.id().toString(),operationId);
            Mutable state=new Mutable(before);state.integrations.put("claim.state",ClaimLink.State.DELETING.name());
            state.integrations.keySet().removeIf(key->key.startsWith("home."));
            Clan after=state.freeze(before.version()+1);save(c,before,after,now);
            return new Result(after,"CLAIM_DELETION_REQUESTED",link.id().toString(),operationId);
        });
    }

    /** Call only after TClaims confirmed this exact lifetime is physically absent. */
    public Result finishClaimDeletion(UUID clanId,UUID claimId) {
        return clearClaimLink(clanId,claimId,ClaimLink.State.DELETING,"CLAIM_DELETED");
    }
    /** Host-only reconciliation after a loaded world's TClaims lookup confirmed physical absence. */
    public Result confirmClaimAbsent(UUID clanId,UUID claimId,String hostNode) {
        Objects.requireNonNull(hostNode);
        if(hostNode.isBlank())throw new IllegalArgumentException("Host node is required");
        return sqlTransaction(c->{
            Clan before=load(c,clanId,true);ClaimLink link=linked(before,claimId);
            if(link==null||!hostNode.equals(link.nodeId())||link.state()==ClaimLink.State.CREATING)
                return new Result(before,"NO_CHANGE","",claimId);
            Mutable state=new Mutable(before);state.integrations.keySet().removeIf(key->key.startsWith("claim.")||key.startsWith("home."));
            Clan after=state.freeze(before.version()+1);save(c,before,after,dbNow(c));
            return new Result(after,"CLAIM_DELETED","",claimId);
        });
    }
    /** Explicit rejection with confirmed absence may release a reservation; timeout alone must never do so. */
    public Result failClaimCreation(UUID clanId,UUID claimId) {
        return clearClaimLink(clanId,claimId,ClaimLink.State.CREATING,"CLAIM_CREATION_REJECTED");
    }
    private Result clearClaimLink(UUID clanId,UUID claimId,ClaimLink.State expected,String code) {
        return sqlTransaction(c->{
            Clan before=load(c,clanId,true);ClaimLink link=linked(before,claimId);
            if(link==null||link.state()!=expected)return new Result(before,"NO_CHANGE","",claimId);
            Mutable state=new Mutable(before);state.integrations.keySet().removeIf(key->key.startsWith("claim.")||key.startsWith("home."));
            Clan after=state.freeze(before.version()+1);save(c,before,after,dbNow(c));
            return new Result(after,code,"",claimId);
        });
    }

    /** Host notifications update occupied area; purchased budget survives resize and deletion. */
    public Result updateClaimBounds(UUID clanId,UUID claimId,String boundsJson,long area) {
        return updateClaimBounds(clanId, claimId, boundsJson, area, null);
    }
    public Result updateClaimBounds(UUID clanId,UUID claimId,String boundsJson,long area,String worldName) {
        ClaimLink.validateBounds(boundsJson,area);
        return sqlTransaction(c->{
            Clan before=load(c,clanId,true);ClaimLink link=linked(before,claimId);
            if(link==null||before.status()!=Clan.Status.ACTIVE||link.state()!=ClaimLink.State.ACTIVE)return new Result(before,"NO_CHANGE","",claimId);
            if(area>before.areaLimit())throw error("AREA_LIMIT");
            boolean sameBounds = link.area()==area && link.boundsJson().equals(boundsJson);
            boolean sameWorldName = worldName == null || worldName.equals(before.integrations().get("claim.world-name"));
            if(sameBounds && sameWorldName)return new Result(before,"NO_CHANGE","",claimId);
            Mutable state=new Mutable(before);state.integrations.put("claim.bounds",boundsJson);state.integrations.put("claim.area",Long.toString(area));
            if(worldName != null) state.integrations.put("claim.world-name",worldName);
            if(state.integrations.containsKey("home.position")&&!ClanHomePolicy.valid(state.integrations))
                state.integrations.keySet().removeIf(key->key.startsWith("home."));
            Clan after=state.freeze(before.version()+1);save(c,before,after,dbNow(c));
            return new Result(after,sameBounds ? "CLAIM_WORLD_UPDATED" : "CLAIM_RESIZED","",claimId);
        });
    }
    private static ClaimLink linked(Clan clan,UUID claimId) {
        Objects.requireNonNull(claimId);
        if(clan==null)return null;
        return clan.claim().filter(link->link.id().equals(claimId)).orElse(null);
    }

    public List<Clan> hostedClaims(String nodeId,int limit){return hostedClaims(nodeId,null,limit);}
    /** UUID cursor pagination includes disbanded clans until the host confirms deletion. */
    public List<Clan> hostedClaims(String nodeId,UUID afterClanId,int limit) {
        Objects.requireNonNull(nodeId);if(limit<1||limit>4096)throw new IllegalArgumentException("limit 1..4096");
        return read(c->{
            List<Clan> result=new ArrayList<>();String cursor=afterClanId==null?"":" AND id>?";
            Object[] args=afterClanId==null?new Object[]{nodeId,limit}:new Object[]{nodeId,afterClanId,limit};
            try(PreparedStatement p=statement(c,"SELECT payload FROM tc_clans WHERE claim_node=? AND claim_state IS NOT NULL"+cursor+" ORDER BY id LIMIT ?",args);ResultSet rs=p.executeQuery()){
                while(rs.next())result.add(decode(rs.getString(1)));
            }
            return List.copyOf(result);
        });
    }
    public Optional<Result> operationResult(UUID operationId) {
        Objects.requireNonNull(operationId);
        return read(c->{
            try(PreparedStatement p=statement(c,"SELECT result FROM tc_operations WHERE operation_uuid=?",operationId);ResultSet rs=p.executeQuery()) {
                if(!rs.next()||rs.getString(1)==null)return Optional.empty();
                StoredResult stored=json.fromJson(rs.getString(1),StoredResult.class);
                return Optional.of(new Result(stored.clanId()==null?null:load(c,stored.clanId(),false),stored.code(),stored.detail(),operationId));
            }
        });
    }

    private static void playerGuard(Connection c,UUID player)throws SQLException {
        update(c,"INSERT IGNORE INTO tc_player_guards(player_uuid) VALUES(?)",player);
        try(PreparedStatement p=statement(c,"SELECT player_uuid FROM tc_player_guards WHERE player_uuid=? FOR UPDATE",player);ResultSet ignored=p.executeQuery()){if(!ignored.next())throw error("PLAYER_LOCK_FAILED");}
    }
    private <T>T sqlTransaction(SqlRead<T> work) {
        for(int attempt=0;;attempt++) {
            try(Connection c=source.getConnection()) {
                c.setTransactionIsolation(Connection.TRANSACTION_READ_COMMITTED);c.setAutoCommit(false);boolean committing=false;
                try{T result=work.run(c);committing=true;c.commit();return result;}
                catch(SQLException e){try{c.rollback();}catch(SQLException rollback){e.addSuppressed(rollback);}if(committing)throw new ClanException("DATABASE_COMMIT_UNKNOWN",e);throw e;}
                catch(RuntimeException e){try{c.rollback();}catch(SQLException rollback){e.addSuppressed(rollback);}throw e;}
            }catch(SQLException e){if(attempt<2&&(e.getErrorCode()==1213||e.getErrorCode()==1205||"40001".equals(e.getSQLState())))continue;throw database(e);}
        }
    }
}
