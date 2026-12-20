package win.megaskill;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.net.URI;
import java.sql.*;
import java.util.*;

/** Server-resolved origin; caller declarations never become authenticated metadata. */
final class Provenance {
    private static final Set<String> RESERVED=Set.of("legacy_unknown","filesystem","local_service","human","unknown");
    private static final ThreadLocal<Write> CURRENT=new ThreadLocal<>();
    record Identity(String platform,String source) {
        static Identity registered(String platform){return platform==null||platform.isBlank()?null:new Identity(canonical(platform),"registered_client");}
        static Identity declared(String platform){return platform==null||platform.isBlank()?null:new Identity(canonical(platform),"declared");}
    }
    record Origin(String platform,String model,String platformSource,String modelSource,String conversationId,String conversationUrl,String agentId) {
        Map<String,Object> at(long time) {
            Map<String,Object> out=new LinkedHashMap<>();
            out.put("platform",platform);out.put("model",model);out.put("platform_source",platformSource);out.put("model_source",modelSource);
            if(conversationId!=null)out.put("conversation_id",conversationId);
            if(conversationUrl!=null)out.put("conversation_url",conversationUrl);
            if(agentId!=null)out.put("agent_id",agentId);
            out.put("recorded_at",History.instant(time));return out;
        }
        String json(long time)throws Exception{return Main.JSON.writeValueAsString(at(time));}
    }
    static final class Write implements AutoCloseable {
        final Origin origin;final ObjectNode event;Object result;
        Write(Origin origin,ObjectNode event){this.origin=origin;this.event=event; if(CURRENT.get()!=null)throw new IllegalStateException("Nested write");CURRENT.set(this);}
        public void close(){CURRENT.remove();}
    }
    static Write current(){return CURRENT.get();}
    static String canonical(String platform){
        String p=platform.strip().toLowerCase(Locale.ROOT).replace(' ','-');
        if(!p.matches("[a-z0-9][a-z0-9_-]{0,119}")||RESERVED.contains(p))throw new IllegalArgumentException("INVALID_PLATFORM");
        return p;
    }
    static Origin resolve(JsonNode a,Identity identity){
        String declared=a.has("platform")?canonical(a.get("platform").asText()):null;
        if(identity!=null&&identity.source.equals("registered_client")&&declared!=null&&!declared.equals(identity.platform))
            throw new IllegalArgumentException("PLATFORM_CONFLICT");
        String platform=identity!=null&&identity.source.equals("registered_client")?identity.platform:declared!=null?declared:identity==null?null:identity.platform;
        if(platform==null)throw new IllegalArgumentException("PLATFORM_REQUIRED: identify the actual AI application");
        String source=identity!=null&&identity.source.equals("registered_client")?identity.source:"declared";
        String model=a.path("model").asText("unknown").strip();
        if(model.isBlank()||model.codePoints().anyMatch(Character::isISOControl))throw new IllegalArgumentException("INVALID_MODEL");
        if(model.equalsIgnoreCase("unknown"))model="unknown";
        String url=optional(a,"conversation_url");
        if(url!=null){
            try{URI u=URI.create(url);if(!"https".equalsIgnoreCase(u.getScheme())||u.getHost()==null||u.getUserInfo()!=null||u.getRawQuery()!=null||u.getRawFragment()!=null)throw new IllegalArgumentException();}
            catch(IllegalArgumentException e){throw new IllegalArgumentException("INVALID_CONVERSATION_URL: HTTPS link without query, fragment or credentials required");}
        }
        return new Origin(platform,model,source,model.equals("unknown")?"unknown":"declared",optional(a,"conversation_id"),url,optional(a,"agent_id"));
    }
    private static String optional(JsonNode a,String field){
        String s=a.path(field).asText(null);if(s!=null&&(s.isBlank()||s.codePoints().anyMatch(Character::isISOControl)))throw new IllegalArgumentException("INVALID_"+field.toUpperCase(Locale.ROOT));return s;
    }
    static Origin fromStored(String json)throws Exception{
        JsonNode a=Main.JSON.readTree(json);
        return new Origin(a.path("platform").asText(),a.path("model").asText(),a.path("platform_source").asText(),a.path("model_source").asText(),a.path("conversation_id").asText(null),a.path("conversation_url").asText(null),a.path("agent_id").asText(null));
    }
    static Origin system(String author){
        String platform="filesystem".equals(author)?"filesystem":"local-model".equals(author)?"local_service":"human";
        return new Origin(platform,"unknown","local_operation","unknown",null,null,null);
    }
    static Origin revision(String action,String author){
        Write w=current();return w!=null&&!"scan".equals(action)&&!"filesystem".equals(author)?w.origin:system(author);
    }
    static Origin event(String author){Write w=current();return w==null?system(author):w.origin;}
    static Map<String,Object> decode(String json,long observed)throws Exception {
        if(json==null||json.isBlank())return new Origin("legacy_unknown","unknown","legacy_unknown","unknown",null,null,null).at(observed);
        return Main.JSON.readValue(json,new com.fasterxml.jackson.core.type.TypeReference<Map<String,Object>>(){});
    }
    /** Additive versioned migration, old origin is deliberately not inferred from author. */
    static void migrate(Connection c)throws SQLException {
        c.setAutoCommit(false);
        try(Statement s=c.createStatement()){
            s.execute("CREATE TABLE IF NOT EXISTS provenance_meta(version INTEGER PRIMARY KEY)");
            boolean done;try(ResultSet r=s.executeQuery("SELECT 1 FROM provenance_meta WHERE version=1")){done=r.next();}
            if(!done){
                for(String table:List.of("versions","knowledge_events")){
                    s.execute("ALTER TABLE "+table+" ADD COLUMN provenance TEXT");
                    s.execute("UPDATE "+table+" SET provenance=json_object('platform','legacy_unknown','model','unknown','platform_source','legacy_unknown','model_source','unknown','recorded_at',strftime('%Y-%m-%dT%H:%M:%fZ',observed/1000.0,'unixepoch'))");
                    s.execute("CREATE TRIGGER "+table+"_origin_required BEFORE INSERT ON "+table+" WHEN new.provenance IS NULL OR json_extract(new.provenance,'$.platform') IS NULL OR json_extract(new.provenance,'$.platform') IN ('','legacy_unknown') OR coalesce(json_extract(new.provenance,'$.model'),'')='' OR coalesce(json_extract(new.provenance,'$.platform_source'),'')='' OR coalesce(json_extract(new.provenance,'$.model_source'),'')='' OR coalesce(json_extract(new.provenance,'$.recorded_at'),'')='' BEGIN SELECT RAISE(ABORT,'PROVENANCE_REQUIRED'); END");
                }
                s.execute("INSERT INTO provenance_meta VALUES(1)");
            }
            s.execute("CREATE TABLE IF NOT EXISTS pending_mcp_writes(skill TEXT NOT NULL,path TEXT NOT NULL,hash TEXT NOT NULL,action TEXT NOT NULL,author TEXT NOT NULL,origin TEXT NOT NULL,event TEXT,PRIMARY KEY(skill,path))");
            c.commit();
        }catch(SQLException e){c.rollback();throw e;}finally{c.setAutoCommit(true);}
    }
}
