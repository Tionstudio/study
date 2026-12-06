package ru.tionstudio.ai.advent.challenge.rag;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.sqlite.SQLiteConfig;

import java.nio.file.Path;
import java.sql.*;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

/** SQLite metadata, versioned documents, FTS5 and per-knowledge-base vec0 indexes. */
public final class RagStore {
    private static final ObjectMapper MAPPER = new ObjectMapper();
    private final String jdbcUrl;
    private final String extensionPath;

    public RagStore(Path dbPath) {
        this(dbPath, Path.of("native", "vec0.dll"));
    }

    public RagStore(Path dbPath, Path extension) {
        jdbcUrl = "jdbc:sqlite:" + dbPath.toAbsolutePath();
        extensionPath = extension.toAbsolutePath().toString();
        init();
    }

    private Connection connect() throws SQLException {
        SQLiteConfig config = new SQLiteConfig();
        config.enableLoadExtension(true);
        Connection c = DriverManager.getConnection(jdbcUrl, config.toProperties());
        try (Statement st = c.createStatement()) {
            st.execute("SELECT load_extension('" + extensionPath.replace("'", "''") + "')");
            st.execute("PRAGMA foreign_keys=ON");
            st.execute("PRAGMA busy_timeout=10000");
        }
        return c;
    }

    private void init() {
        try (Connection c = connect(); Statement st = c.createStatement()) {
            st.executeUpdate("CREATE TABLE IF NOT EXISTS rag_kb(id TEXT PRIMARY KEY,name TEXT NOT NULL,description TEXT NOT NULL DEFAULT '',active INTEGER NOT NULL DEFAULT 1,embedding_base_url TEXT NOT NULL,embedding_api_key TEXT NOT NULL DEFAULT '',embedding_model TEXT NOT NULL,dimension INTEGER NOT NULL DEFAULT 0,settings_json TEXT NOT NULL DEFAULT '{}',created_at TEXT NOT NULL DEFAULT(datetime('now'))) ");
            try { st.executeUpdate("ALTER TABLE rag_kb ADD COLUMN settings_json TEXT NOT NULL DEFAULT '{}'"); }
            catch (SQLException ignored) { /* Existing installations already have the column. */ }
            st.executeUpdate("CREATE TABLE IF NOT EXISTS rag_documents(id TEXT PRIMARY KEY,kb_id TEXT NOT NULL,name TEXT NOT NULL,source_type TEXT NOT NULL,sha256 TEXT NOT NULL,active INTEGER NOT NULL DEFAULT 1,current_version_id TEXT,created_at TEXT NOT NULL DEFAULT(datetime('now')),updated_at TEXT NOT NULL DEFAULT(datetime('now')),FOREIGN KEY(kb_id) REFERENCES rag_kb(id) ON DELETE CASCADE)");
            st.executeUpdate("CREATE TABLE IF NOT EXISTS rag_versions(id TEXT PRIMARY KEY,document_id TEXT NOT NULL,number INTEGER NOT NULL,status TEXT NOT NULL,active INTEGER NOT NULL DEFAULT 1,source BLOB NOT NULL,raw_markdown TEXT NOT NULL DEFAULT '',cleaned_markdown TEXT NOT NULL DEFAULT '',settings_json TEXT NOT NULL DEFAULT '{}',stats_json TEXT NOT NULL DEFAULT '{}',created_at TEXT NOT NULL DEFAULT(datetime('now')),published_at TEXT,UNIQUE(document_id,number),FOREIGN KEY(document_id) REFERENCES rag_documents(id) ON DELETE CASCADE)");
            st.executeUpdate("CREATE TABLE IF NOT EXISTS rag_chunks(id INTEGER PRIMARY KEY AUTOINCREMENT,version_id TEXT NOT NULL,position INTEGER NOT NULL,text TEXT NOT NULL,metadata_json TEXT NOT NULL DEFAULT '{}',quarantined INTEGER NOT NULL DEFAULT 0,quarantine_reason TEXT NOT NULL DEFAULT '',embedding BLOB,FOREIGN KEY(version_id) REFERENCES rag_versions(id) ON DELETE CASCADE)");
            st.executeUpdate("CREATE INDEX IF NOT EXISTS rag_chunks_version ON rag_chunks(version_id,position)");
            st.executeUpdate("CREATE VIRTUAL TABLE IF NOT EXISTS rag_chunks_fts USING fts5(text,content='rag_chunks',content_rowid='id')");
            st.executeUpdate("CREATE TRIGGER IF NOT EXISTS rag_chunks_ai AFTER INSERT ON rag_chunks BEGIN INSERT INTO rag_chunks_fts(rowid,text) VALUES(new.id,new.text); END");
            st.executeUpdate("CREATE TRIGGER IF NOT EXISTS rag_chunks_ad AFTER DELETE ON rag_chunks BEGIN INSERT INTO rag_chunks_fts(rag_chunks_fts,rowid,text) VALUES('delete',old.id,old.text); END");
            st.executeUpdate("CREATE TRIGGER IF NOT EXISTS rag_chunks_au AFTER UPDATE OF text ON rag_chunks BEGIN INSERT INTO rag_chunks_fts(rag_chunks_fts,rowid,text) VALUES('delete',old.id,old.text); INSERT INTO rag_chunks_fts(rowid,text) VALUES(new.id,new.text); END");
            st.executeUpdate("CREATE TABLE IF NOT EXISTS rag_runs(id TEXT PRIMARY KEY,version_id TEXT NOT NULL,stage TEXT NOT NULL,status TEXT NOT NULL,settings_json TEXT NOT NULL,stats_json TEXT NOT NULL DEFAULT '{}',error TEXT NOT NULL DEFAULT '',created_at TEXT NOT NULL DEFAULT(datetime('now')),updated_at TEXT NOT NULL DEFAULT(datetime('now')),FOREIGN KEY(version_id) REFERENCES rag_versions(id) ON DELETE CASCADE)");
            st.executeUpdate("CREATE TABLE IF NOT EXISTS rag_logs(id INTEGER PRIMARY KEY AUTOINCREMENT,run_id TEXT,action TEXT NOT NULL,details_json TEXT NOT NULL DEFAULT '{}',created_at TEXT NOT NULL DEFAULT(datetime('now')))");
            st.executeUpdate("CREATE TABLE IF NOT EXISTS rag_vector_indexes(kb_id TEXT PRIMARY KEY,table_name TEXT NOT NULL,dimension INTEGER NOT NULL,FOREIGN KEY(kb_id) REFERENCES rag_kb(id) ON DELETE CASCADE)");
            st.executeUpdate("INSERT OR IGNORE INTO rag_kb(id,name,description,embedding_base_url,embedding_model) VALUES('default','Основная база','Локальная база знаний','http://127.0.0.1:1234/v1','text-embedding-qwen3-embedding-4b')");
            st.executeUpdate("UPDATE rag_kb SET embedding_base_url='http://127.0.0.1:1234/v1',embedding_model='text-embedding-qwen3-embedding-4b' WHERE id='default' AND embedding_model='Qwen3-Embedding'");
            st.executeUpdate("UPDATE rag_runs SET status='failed',error='Выполнение прервано перезапуском приложения; этап можно повторить',updated_at=datetime('now') WHERE status='running'");
        } catch (Exception e) {
            throw new IllegalStateException("Не удалось инициализировать RAG SQLite/sqlite-vec: " + e.getMessage(), e);
        }
    }

    public ObjectNode createKnowledgeBase(JsonNode input) {
        String id = input.path("id").asText("").trim();
        if (id.isBlank()) id = UUID.randomUUID().toString();
        if (!id.matches("[a-zA-Z0-9][a-zA-Z0-9_.-]{0,63}")) throw new IllegalArgumentException("Некорректный ID базы знаний");
        String name = input.path("name").asText("").trim();
        if (name.isBlank()) throw new IllegalArgumentException("Название базы обязательно");
        try (Connection c = connect(); PreparedStatement ps = c.prepareStatement("INSERT INTO rag_kb(id,name,description,embedding_base_url,embedding_api_key,embedding_model) VALUES(?,?,?,?,?,?)")) {
            ps.setString(1,id); ps.setString(2,name); ps.setString(3,input.path("description").asText(""));
            ps.setString(4,input.path("embeddingBaseUrl").asText("http://127.0.0.1:1234/v1"));
            ps.setString(5,input.path("embeddingApiKey").asText(""));
            ps.setString(6,input.path("embeddingModel").asText("text-embedding-qwen3-embedding-4b"));
            ps.executeUpdate();
        } catch (SQLException e) { throw sql(e); }
        log(null,"kb_created",input);
        return knowledgeBase(id);
    }

    public ArrayNode knowledgeBases() {
        ArrayNode result = MAPPER.createArrayNode();
        try (Connection c = connect(); Statement st = c.createStatement(); ResultSet rs = st.executeQuery("SELECT k.*,(SELECT COUNT(*) FROM rag_documents d WHERE d.kb_id=k.id) documents FROM rag_kb k ORDER BY name")) {
            while (rs.next()) result.add(kb(rs));
        } catch (SQLException e) { throw sql(e); }
        return result;
    }

    public ObjectNode knowledgeBase(String id) {
        try (Connection c = connect(); PreparedStatement ps = c.prepareStatement("SELECT * FROM rag_kb WHERE id=?")) {
            ps.setString(1,id); try(ResultSet rs=ps.executeQuery()) { if(!rs.next()) throw new IllegalArgumentException("База знаний не найдена"); return kb(rs); }
        } catch (SQLException e) { throw sql(e); }
    }

    public ObjectNode updateKnowledgeBaseSettings(String id, JsonNode settings) {
        if (!settings.isObject()) throw new IllegalArgumentException("Настройки базы должны быть JSON-объектом");
        knowledgeBase(id);
        try (Connection c = connect(); PreparedStatement ps = c.prepareStatement(
                "UPDATE rag_kb SET settings_json=? WHERE id=?")) {
            ps.setString(1, settings.toString()); ps.setString(2, id);
            ps.executeUpdate();
        } catch (SQLException e) { throw sql(e); }
        log(null, "kb_relevance_settings_updated", MAPPER.createObjectNode().put("kbId", id).set("settings", settings));
        return knowledgeBase(id);
    }

    private static ObjectNode kb(ResultSet rs) throws SQLException {
        ObjectNode item=MAPPER.createObjectNode();
        item.put("id",rs.getString("id")).put("name",rs.getString("name")).put("description",rs.getString("description"))
                .put("active",rs.getInt("active")!=0).put("embeddingBaseUrl",rs.getString("embedding_base_url"))
                .put("embeddingModel",rs.getString("embedding_model")).put("dimension",rs.getInt("dimension"));
        item.set("relevance", json(rs.getString("settings_json")));
        return item;
    }

    public ObjectNode createRun(String kbId,String documentId,String name,String sourceType,byte[] source,String sha,JsonNode settings) {
        String runId=UUID.randomUUID().toString(),versionId=UUID.randomUUID().toString();
        try(Connection c=connect()) {
            c.setAutoCommit(false);
            try {
                if(documentId==null||documentId.isBlank()) {
                    documentId=UUID.randomUUID().toString();
                    try(PreparedStatement ps=c.prepareStatement("INSERT INTO rag_documents(id,kb_id,name,source_type,sha256) VALUES(?,?,?,?,?)")) {
                        ps.setString(1,documentId);ps.setString(2,kbId);ps.setString(3,name);ps.setString(4,sourceType);ps.setString(5,sha);ps.executeUpdate();
                    }
                } else {
                    try(PreparedStatement ps=c.prepareStatement("UPDATE rag_documents SET name=?,source_type=?,sha256=?,updated_at=datetime('now') WHERE id=? AND kb_id=?")) {
                        ps.setString(1,name);ps.setString(2,sourceType);ps.setString(3,sha);ps.setString(4,documentId);ps.setString(5,kbId);
                        if(ps.executeUpdate()!=1) throw new IllegalArgumentException("Документ не найден в выбранной базе");
                    }
                }
                int number;
                try(PreparedStatement ps=c.prepareStatement("SELECT COALESCE(MAX(number),0)+1 FROM rag_versions WHERE document_id=?")) {ps.setString(1,documentId);try(ResultSet rs=ps.executeQuery()){rs.next();number=rs.getInt(1);}}
                try(PreparedStatement ps=c.prepareStatement("INSERT INTO rag_versions(id,document_id,number,status,source,settings_json) VALUES(?,?,?,'draft',?,?)")) {
                    ps.setString(1,versionId);ps.setString(2,documentId);ps.setInt(3,number);ps.setBytes(4,source);ps.setString(5,settings.toString());ps.executeUpdate();
                }
                try(PreparedStatement ps=c.prepareStatement("INSERT INTO rag_runs(id,version_id,stage,status,settings_json) VALUES(?,?,'convert','awaiting_confirmation',?)")) {ps.setString(1,runId);ps.setString(2,versionId);ps.setString(3,settings.toString());ps.executeUpdate();}
                c.commit();
            } catch(Exception e){c.rollback();throw e;} finally{c.setAutoCommit(true);}
        }catch(Exception e){throw e instanceof IllegalArgumentException iae?iae:sql(e);}
        ObjectNode result=run(runId);log(runId,"run_created",result);return result;
    }

    public ObjectNode run(String id) {
        try(Connection c=connect();PreparedStatement ps=c.prepareStatement("SELECT r.*,v.document_id,v.number,d.kb_id,d.name document_name FROM rag_runs r JOIN rag_versions v ON v.id=r.version_id JOIN rag_documents d ON d.id=v.document_id WHERE r.id=?")){
            ps.setString(1,id);try(ResultSet rs=ps.executeQuery()){if(!rs.next())throw new IllegalArgumentException("Запуск не найден");return run(rs);}
        }catch(SQLException e){throw sql(e);}
    }

    private static ObjectNode run(ResultSet rs)throws SQLException{
        ObjectNode item=MAPPER.createObjectNode();item.put("id",rs.getString("id")).put("versionId",rs.getString("version_id"))
                .put("documentId",rs.getString("document_id")).put("version",rs.getInt("number")).put("kbId",rs.getString("kb_id"))
                .put("documentName",rs.getString("document_name")).put("stage",rs.getString("stage")).put("status",rs.getString("status"))
                .put("error",rs.getString("error"));item.set("settings",json(rs.getString("settings_json")));item.set("stats",json(rs.getString("stats_json")));return item;
    }

    public ArrayNode runs(int limit){ArrayNode out=MAPPER.createArrayNode();try(Connection c=connect();PreparedStatement ps=c.prepareStatement("SELECT r.*,v.document_id,v.number,d.kb_id,d.name document_name FROM rag_runs r JOIN rag_versions v ON v.id=r.version_id JOIN rag_documents d ON d.id=v.document_id ORDER BY r.updated_at DESC,r.created_at DESC LIMIT ?")){ps.setInt(1,limit);try(ResultSet rs=ps.executeQuery()){while(rs.next())out.add(run(rs));}}catch(SQLException e){throw sql(e);}return out;}

    public ObjectNode versionContext(String runId) {
        try(Connection c=connect();PreparedStatement ps=c.prepareStatement("SELECT v.*,d.kb_id,d.name document_name,d.source_type,k.embedding_base_url,k.embedding_api_key,k.embedding_model,k.dimension FROM rag_runs r JOIN rag_versions v ON v.id=r.version_id JOIN rag_documents d ON d.id=v.document_id JOIN rag_kb k ON k.id=d.kb_id WHERE r.id=?")){
            ps.setString(1,runId);try(ResultSet rs=ps.executeQuery()){if(!rs.next())throw new IllegalArgumentException("Запуск не найден");ObjectNode out=MAPPER.createObjectNode();out.put("versionId",rs.getString("id")).put("documentId",rs.getString("document_id")).put("kbId",rs.getString("kb_id")).put("documentName",rs.getString("document_name")).put("sourceType",rs.getString("source_type")).put("embeddingBaseUrl",rs.getString("embedding_base_url")).put("embeddingApiKey",rs.getString("embedding_api_key")).put("embeddingModel",rs.getString("embedding_model")).put("dimension",rs.getInt("dimension"));out.put("rawMarkdown",rs.getString("raw_markdown"));out.put("cleanedMarkdown",rs.getString("cleaned_markdown"));out.put("source",java.util.Base64.getEncoder().encodeToString(rs.getBytes("source")));return out;}
        }catch(SQLException e){throw sql(e);}
    }

    public void updateStage(String runId,String stage,String status,JsonNode stats){try(Connection c=connect();PreparedStatement ps=c.prepareStatement("UPDATE rag_runs SET stage=?,status=?,stats_json=?,error='',updated_at=datetime('now') WHERE id=?")){ps.setString(1,stage);ps.setString(2,status);ps.setString(3,stats.toString());ps.setString(4,runId);ps.executeUpdate();}catch(SQLException e){throw sql(e);}}
    public void failRun(String runId,String error){try(Connection c=connect();PreparedStatement ps=c.prepareStatement("UPDATE rag_runs SET status='failed',error=?,updated_at=datetime('now') WHERE id=?")){ps.setString(1,error);ps.setString(2,runId);ps.executeUpdate();}catch(SQLException e){throw sql(e);}log(runId,"run_failed",MAPPER.createObjectNode().put("error",error));}
    public void cancelRun(String runId){updateStage(runId,run(runId).path("stage").asText(),"cancelled",run(runId).path("stats"));log(runId,"run_cancelled",MAPPER.createObjectNode());}
    public void saveMarkdown(String versionId,String raw,String cleaned){try(Connection c=connect();PreparedStatement ps=c.prepareStatement("UPDATE rag_versions SET raw_markdown=COALESCE(?,raw_markdown),cleaned_markdown=COALESCE(?,cleaned_markdown) WHERE id=?")){ps.setString(1,raw);ps.setString(2,cleaned);ps.setString(3,versionId);ps.executeUpdate();}catch(SQLException e){throw sql(e);}}

    public record Chunk(String text,String metadata,boolean quarantined,String reason){}
    public void replaceChunks(String versionId,List<Chunk> chunks){
        try(Connection c=connect()){
            c.setAutoCommit(false);
            try{
                try(PreparedStatement ps=c.prepareStatement("DELETE FROM rag_chunks WHERE version_id=?")){ps.setString(1,versionId);ps.executeUpdate();}
                for(int i=0;i<chunks.size();i++){
                    Chunk chunk=chunks.get(i);
                    try(PreparedStatement ps=c.prepareStatement("INSERT INTO rag_chunks(version_id,position,text,metadata_json,quarantined,quarantine_reason) VALUES(?,?,?,?,?,?)")){
                        ps.setString(1,versionId);ps.setInt(2,i);ps.setString(3,chunk.text());ps.setString(4,chunk.metadata());
                        ps.setInt(5,chunk.quarantined()?1:0);ps.setString(6,chunk.reason());ps.executeUpdate();
                    }
                }
                c.commit();
            }catch(Exception e){c.rollback();throw e;}finally{c.setAutoCommit(true);}
        }catch(SQLException e){throw sql(e);}
    }

    public ArrayNode chunks(String versionId,boolean onlyEmbeddable){ArrayNode out=MAPPER.createArrayNode();String sql="SELECT * FROM rag_chunks WHERE version_id=?"+(onlyEmbeddable?" AND quarantined=0":"")+" ORDER BY position";try(Connection c=connect();PreparedStatement ps=c.prepareStatement(sql)){ps.setString(1,versionId);try(ResultSet rs=ps.executeQuery()){while(rs.next()){ObjectNode item=MAPPER.createObjectNode();item.put("id",rs.getLong("id")).put("position",rs.getInt("position")).put("text",rs.getString("text")).put("quarantined",rs.getInt("quarantined")!=0).put("quarantineReason",rs.getString("quarantine_reason")).put("hasEmbedding",rs.getBytes("embedding")!=null);item.set("metadata",json(rs.getString("metadata_json")));out.add(item);}}}catch(SQLException e){throw sql(e);}return out;}

    public void saveEmbedding(long chunkId,float[] vector){try(Connection c=connect();PreparedStatement ps=c.prepareStatement("UPDATE rag_chunks SET embedding=? WHERE id=?")){ps.setBytes(1,EmbeddingClient.bytes(vector));ps.setLong(2,chunkId);ps.executeUpdate();}catch(SQLException e){throw sql(e);}}

    public void ensureVectorIndex(String kbId,int dimension){if(dimension<1||dimension>65536)throw new IllegalArgumentException("Некорректная размерность вектора");try(Connection c=connect()){c.setAutoCommit(false);try{String table="rag_vec_"+kbId.replaceAll("[^a-zA-Z0-9_]","_");Integer old=null;try(PreparedStatement ps=c.prepareStatement("SELECT dimension FROM rag_vector_indexes WHERE kb_id=?")){ps.setString(1,kbId);try(ResultSet rs=ps.executeQuery()){if(rs.next())old=rs.getInt(1);}}if(old!=null&&old!=dimension)throw new IllegalArgumentException("Размерность базы "+old+" не совпадает с моделью "+dimension+"; требуется новая база или переиндексация");if(old==null){try(Statement st=c.createStatement()){st.executeUpdate("CREATE VIRTUAL TABLE "+table+" USING vec0(embedding float["+dimension+"] distance_metric=cosine)");}try(PreparedStatement ps=c.prepareStatement("INSERT INTO rag_vector_indexes(kb_id,table_name,dimension) VALUES(?,?,?)")){ps.setString(1,kbId);ps.setString(2,table);ps.setInt(3,dimension);ps.executeUpdate();}try(PreparedStatement ps=c.prepareStatement("UPDATE rag_kb SET dimension=? WHERE id=?")){ps.setInt(1,dimension);ps.setString(2,kbId);ps.executeUpdate();}}c.commit();}catch(Exception e){c.rollback();throw e;}finally{c.setAutoCommit(true);}}catch(SQLException e){throw sql(e);}}

    public void publish(String runId,String versionId,String kbId,JsonNode stats){try(Connection c=connect()){c.setAutoCommit(false);try{String documentId;try(PreparedStatement ps=c.prepareStatement("SELECT document_id FROM rag_versions WHERE id=?")){ps.setString(1,versionId);try(ResultSet rs=ps.executeQuery()){if(!rs.next())throw new IllegalArgumentException("Версия не найдена");documentId=rs.getString(1);}}String table=null;try(PreparedStatement ps=c.prepareStatement("SELECT table_name FROM rag_vector_indexes WHERE kb_id=?")){ps.setString(1,kbId);try(ResultSet rs=ps.executeQuery()){if(rs.next())table=rs.getString(1);}}if(table==null)throw new IllegalArgumentException("Векторный индекс не создан");try(PreparedStatement select=c.prepareStatement("SELECT id,embedding FROM rag_chunks WHERE version_id=? AND quarantined=0")){select.setString(1,versionId);try(ResultSet rs=select.executeQuery()){while(rs.next()){long id=rs.getLong(1);try(PreparedStatement del=c.prepareStatement("DELETE FROM "+table+" WHERE rowid=?")){del.setLong(1,id);del.executeUpdate();}try(PreparedStatement ins=c.prepareStatement("INSERT INTO "+table+"(rowid,embedding) VALUES(?,?)")){ins.setLong(1,id);ins.setBytes(2,rs.getBytes(2));ins.executeUpdate();}}}}
                try(PreparedStatement ps=c.prepareStatement("UPDATE rag_versions SET status='published',published_at=datetime('now'),stats_json=? WHERE id=?")){ps.setString(1,stats.toString());ps.setString(2,versionId);ps.executeUpdate();}try(PreparedStatement ps=c.prepareStatement("UPDATE rag_documents SET current_version_id=?,updated_at=datetime('now') WHERE id=?")){ps.setString(1,versionId);ps.setString(2,documentId);ps.executeUpdate();}try(PreparedStatement ps=c.prepareStatement("UPDATE rag_runs SET stage='publish',status='completed',stats_json=?,updated_at=datetime('now') WHERE id=?")){ps.setString(1,stats.toString());ps.setString(2,runId);ps.executeUpdate();}c.commit();}catch(Exception e){c.rollback();throw e;}finally{c.setAutoCommit(true);}}catch(Exception e){throw e instanceof IllegalArgumentException iae?iae:sql(e);}log(runId,"run_completed",stats);}

    public ArrayNode documents(String kbId){
        ArrayNode out=MAPPER.createArrayNode();
        String sql="SELECT d.*,v.number version_number,v.status version_status,v.stats_json,v.created_at version_created_at,v.published_at FROM rag_documents d LEFT JOIN rag_versions v ON v.id=d.current_version_id "+(kbId.isBlank()?"":"WHERE d.kb_id=? ")+"ORDER BY d.updated_at DESC,d.name";
        try(Connection c=connect();PreparedStatement ps=c.prepareStatement(sql)){
            if(!kbId.isBlank())ps.setString(1,kbId);
            try(ResultSet rs=ps.executeQuery()){
                while(rs.next()){
                    ObjectNode item=MAPPER.createObjectNode();String id=rs.getString("id");String versionId=rs.getString("current_version_id");
                    item.put("id",id).put("kbId",rs.getString("kb_id")).put("name",rs.getString("name")).put("sourceType",rs.getString("source_type"))
                            .put("sha256",rs.getString("sha256")).put("active",rs.getInt("active")!=0).put("currentVersionId",versionId)
                            .put("version",rs.getInt("version_number")).put("status",rs.getString("version_status"))
                            .put("versionCreatedAt",rs.getString("version_created_at")).put("publishedAt",rs.getString("published_at"));
                    item.set("importStats",json(rs.getString("stats_json")));
                    item.set("chunkStats",chunkStats(versionId));item.set("versions",versions(id));out.add(item);
                }
            }
        }catch(SQLException e){throw sql(e);}return out;
    }
    private ArrayNode versions(String documentId){ArrayNode out=MAPPER.createArrayNode();try(Connection c=connect();PreparedStatement ps=c.prepareStatement("SELECT id,number,status,active,created_at,published_at FROM rag_versions WHERE document_id=? ORDER BY number DESC")){ps.setString(1,documentId);try(ResultSet rs=ps.executeQuery()){while(rs.next())out.add(MAPPER.createObjectNode().put("id",rs.getString(1)).put("number",rs.getInt(2)).put("status",rs.getString(3)).put("active",rs.getInt(4)!=0).put("createdAt",rs.getString(5)).put("publishedAt",rs.getString(6)));}}catch(SQLException e){throw sql(e);}return out;}

    private ObjectNode chunkStats(String versionId){
        ObjectNode out=MAPPER.createObjectNode();
        if(versionId==null||versionId.isBlank())return out;
        String sql="SELECT COUNT(*) total,COALESCE(SUM(LENGTH(text)),0) total_characters,COALESCE(AVG(LENGTH(text)),0) average_characters,COALESCE(MIN(LENGTH(text)),0) min_characters,COALESCE(MAX(LENGTH(text)),0) max_characters,COALESCE(SUM(quarantined),0) quarantined,COALESCE(SUM(CASE WHEN embedding IS NOT NULL THEN 1 ELSE 0 END),0) embeddings FROM rag_chunks WHERE version_id=?";
        try(Connection c=connect();PreparedStatement ps=c.prepareStatement(sql)){
            ps.setString(1,versionId);try(ResultSet rs=ps.executeQuery()){if(rs.next())out.put("total",rs.getInt("total")).put("totalCharacters",rs.getInt("total_characters"))
                    .put("averageCharacters",Math.round(rs.getDouble("average_characters"))).put("minCharacters",rs.getInt("min_characters"))
                    .put("maxCharacters",rs.getInt("max_characters")).put("quarantined",rs.getInt("quarantined")).put("embeddings",rs.getInt("embeddings"));}
        }catch(SQLException e){throw sql(e);}return out;
    }

    public ObjectNode documentChunks(String documentId,String versionId){
        ObjectNode out=MAPPER.createObjectNode();
        String sql="SELECT d.id,d.name,d.current_version_id,v.id selected_version_id,v.stats_json,v.created_at,v.published_at FROM rag_documents d LEFT JOIN rag_versions v ON v.id=COALESCE(NULLIF(?,''),d.current_version_id) AND v.document_id=d.id WHERE d.id=?";
        try(Connection c=connect();PreparedStatement ps=c.prepareStatement(sql)){
            ps.setString(1,versionId==null?"":versionId);ps.setString(2,documentId);try(ResultSet rs=ps.executeQuery()){
                if(!rs.next())throw new IllegalArgumentException("Документ не найден");
                String selected=rs.getString("selected_version_id");
                if(selected==null){
                    if(versionId!=null&&!versionId.isBlank())throw new IllegalArgumentException("Версия не найдена у этого документа");
                    throw new IllegalArgumentException("У документа ещё нет опубликованной версии");
                }
                out.put("documentId",documentId).put("documentName",rs.getString("name")).put("versionId",selected)
                        .put("versionCreatedAt",rs.getString("created_at")).put("createdAt",rs.getString("created_at")).put("publishedAt",rs.getString("published_at"));
                out.set("importStats",json(rs.getString("stats_json")));out.set("chunkStats",chunkStats(selected));out.set("chunks",chunks(selected,false));return out;
            }
        }catch(SQLException e){throw sql(e);}
    }

    public void setDocumentActive(String id,boolean active){execute("UPDATE rag_documents SET active=?,updated_at=datetime('now') WHERE id=?",active?1:0,id);log(null,active?"document_activated":"document_deactivated",MAPPER.createObjectNode().put("documentId",id));}
    public void setVersionActive(String id,boolean active){execute("UPDATE rag_versions SET active=? WHERE id=?",active?1:0,id);log(null,active?"version_activated":"version_deactivated",MAPPER.createObjectNode().put("versionId",id));}
    public void setCurrentVersion(String documentId,String versionId){try(Connection c=connect();PreparedStatement ps=c.prepareStatement("UPDATE rag_documents SET current_version_id=?,updated_at=datetime('now') WHERE id=? AND EXISTS(SELECT 1 FROM rag_versions v WHERE v.id=? AND v.document_id=? AND v.status='published')")){ps.setString(1,versionId);ps.setString(2,documentId);ps.setString(3,versionId);ps.setString(4,documentId);if(ps.executeUpdate()!=1)throw new IllegalArgumentException("Опубликованная версия не найдена");}catch(SQLException e){throw sql(e);}log(null,"current_version_changed",MAPPER.createObjectNode().put("documentId",documentId).put("versionId",versionId));}
    public void deleteDocument(String id){
        try(Connection c=connect()){
            c.setAutoCommit(false);
            try{
                String table=null;
                try(PreparedStatement ps=c.prepareStatement("SELECT i.table_name FROM rag_documents d JOIN rag_vector_indexes i ON i.kb_id=d.kb_id WHERE d.id=?")){
                    ps.setString(1,id);try(ResultSet rs=ps.executeQuery()){if(rs.next())table=rs.getString(1);}
                }
                if(table!=null){
                    List<Long> chunkIds=new ArrayList<>();
                    try(PreparedStatement ps=c.prepareStatement("SELECT c.id FROM rag_chunks c JOIN rag_versions v ON v.id=c.version_id WHERE v.document_id=?")){
                        ps.setString(1,id);try(ResultSet rs=ps.executeQuery()){while(rs.next())chunkIds.add(rs.getLong(1));}
                    }
                    try(PreparedStatement ps=c.prepareStatement("DELETE FROM "+table+" WHERE rowid=?")){
                        for(long chunkId:chunkIds){ps.setLong(1,chunkId);ps.addBatch();}ps.executeBatch();
                    }
                }
                try(PreparedStatement ps=c.prepareStatement("DELETE FROM rag_documents WHERE id=?")){
                    ps.setString(1,id);if(ps.executeUpdate()!=1)throw new IllegalArgumentException("Документ не найден");
                }
                c.commit();
            }catch(Exception e){c.rollback();throw e;}finally{c.setAutoCommit(true);}
        }catch(Exception e){throw e instanceof IllegalArgumentException iae?iae:sql(e);}
        log(null,"document_deleted",MAPPER.createObjectNode().put("documentId",id));
    }
    private void execute(String sql,Object...args){try(Connection c=connect();PreparedStatement ps=c.prepareStatement(sql)){for(int i=0;i<args.length;i++)ps.setObject(i+1,args[i]);if(ps.executeUpdate()!=1)throw new IllegalArgumentException("Запись не найдена");}catch(SQLException e){throw sql(e);}}

    public ArrayNode logs(String runId,int limit){ArrayNode out=MAPPER.createArrayNode();String sql="SELECT * FROM rag_logs "+(runId.isBlank()?"":"WHERE run_id=? ")+"ORDER BY id DESC LIMIT ?";try(Connection c=connect();PreparedStatement ps=c.prepareStatement(sql)){int index=1;if(!runId.isBlank())ps.setString(index++,runId);ps.setInt(index,limit);try(ResultSet rs=ps.executeQuery()){while(rs.next()){ObjectNode item=MAPPER.createObjectNode();item.put("id",rs.getLong("id")).put("runId",rs.getString("run_id")).put("action",rs.getString("action")).put("createdAt",rs.getString("created_at"));item.set("details",json(rs.getString("details_json")));out.add(item);}}}catch(SQLException e){throw sql(e);}return out;}
    public void log(String runId,String action,JsonNode details){try(Connection c=connect();PreparedStatement ps=c.prepareStatement("INSERT INTO rag_logs(run_id,action,details_json) VALUES(?,?,?)")){ps.setString(1,runId);ps.setString(2,action);ps.setString(3,details==null?"{}":details.toString());ps.executeUpdate();}catch(SQLException e){throw sql(e);}}

    public List<VectorResult> vectorSearch(String kbId,byte[] query,int limit){List<VectorResult> out=new ArrayList<>();try(Connection c=connect()){String table;try(PreparedStatement ps=c.prepareStatement("SELECT table_name FROM rag_vector_indexes WHERE kb_id=?")){ps.setString(1,kbId);try(ResultSet rs=ps.executeQuery()){if(!rs.next())return out;table=rs.getString(1);}}try(PreparedStatement ps=c.prepareStatement("SELECT rowid,distance FROM "+table+" WHERE embedding MATCH ? AND k=?")){ps.setBytes(1,query);ps.setInt(2,Math.max(limit,limit*5));try(ResultSet rs=ps.executeQuery()){while(rs.next())out.add(new VectorResult(rs.getLong(1),Math.max(0,1-rs.getDouble(2))));}}}catch(SQLException e){throw sql(e);}return out;}
    public record VectorResult(long chunkId,double score){}
    public ArrayNode bm25(String kbId,String query,int limit){ArrayNode out=MAPPER.createArrayNode();String match=ftsQuery(query);if(match.isBlank())return out;String sql="SELECT c.id,bm25(rag_chunks_fts) rank FROM rag_chunks_fts JOIN rag_chunks c ON c.id=rag_chunks_fts.rowid JOIN rag_versions v ON v.id=c.version_id JOIN rag_documents d ON d.id=v.document_id JOIN rag_kb k ON k.id=d.kb_id WHERE rag_chunks_fts MATCH ? AND d.kb_id=? AND d.active=1 AND k.active=1 AND v.id=d.current_version_id AND v.status='published' AND v.active=1 AND c.quarantined=0 ORDER BY rank LIMIT ?";try(Connection c=connect();PreparedStatement ps=c.prepareStatement(sql)){ps.setString(1,match);ps.setString(2,kbId);ps.setInt(3,limit);try(ResultSet rs=ps.executeQuery()){while(rs.next())out.add(MAPPER.createObjectNode().put("chunkId",rs.getLong(1)).put("score",Math.max(0,-rs.getDouble(2))/(1.0+Math.max(0,-rs.getDouble(2)))));}}catch(SQLException e){throw sql(e);}return out;}
    public ObjectNode chunkResult(long id){try(Connection c=connect();PreparedStatement ps=c.prepareStatement("SELECT c.*,d.id document_id,d.name document_name,k.id kb_id,k.name kb_name,v.id version_id,v.number,v.cleaned_markdown FROM rag_chunks c JOIN rag_versions v ON v.id=c.version_id JOIN rag_documents d ON d.id=v.document_id JOIN rag_kb k ON k.id=d.kb_id WHERE c.id=? AND d.active=1 AND k.active=1 AND v.id=d.current_version_id AND v.status='published' AND v.active=1 AND c.quarantined=0")){ps.setLong(1,id);try(ResultSet rs=ps.executeQuery()){if(!rs.next())return null;ObjectNode item=MAPPER.createObjectNode();item.put("chunkId",id).put("kbId",rs.getString("kb_id")).put("kbName",rs.getString("kb_name")).put("documentId",rs.getString("document_id")).put("documentName",rs.getString("document_name")).put("versionId",rs.getString("version_id")).put("version",rs.getInt("number")).put("position",rs.getInt("position")).put("text",rs.getString("text"));ObjectNode metadata=(ObjectNode)json(rs.getString("metadata_json"));int start=metadata.path("start").asInt(-1);if(start>=0&&!metadata.has("paragraphStart")){int end=Math.max(start,metadata.path("end").asInt(start+1)-1);metadata.put("paragraphStart",paragraphAt(rs.getString("cleaned_markdown"),start)).put("paragraphEnd",paragraphAt(rs.getString("cleaned_markdown"),end));}item.set("metadata",metadata);return item;}}catch(SQLException e){throw sql(e);}}
    private static int paragraphAt(String document,int position){if(document==null||document.isBlank())return 0;int paragraph=1;var matcher=java.util.regex.Pattern.compile("\\r?\\n\\s*\\r?\\n").matcher(document);while(matcher.find()&&matcher.start()<position)paragraph++;return paragraph;}

    /** Same published version only. Parent context is the complete chunk sequence with the same heading. */
    public ArrayNode contextChunks(long id, int neighborWindow, boolean parentContext) {
        ObjectNode anchor = chunkResult(id);
        ArrayNode out = MAPPER.createArrayNode();
        if (anchor == null) return out;
        String sql = "SELECT c.id,c.position FROM rag_chunks c JOIN rag_versions v ON v.id=c.version_id JOIN rag_documents d ON d.id=v.document_id "
                + "WHERE c.version_id=? AND c.quarantined=0 AND v.id=d.current_version_id AND v.status='published' AND v.active=1 AND d.active=1 ORDER BY c.position";
        List<ObjectNode> chunks = new ArrayList<>();
        try (Connection c = connect(); PreparedStatement ps = c.prepareStatement(sql)) {
            ps.setString(1, anchor.path("versionId").asText());
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) chunks.add(MAPPER.createObjectNode().put("id", rs.getLong(1)).put("position", rs.getInt(2)));
            }
        } catch (SQLException e) { throw sql(e); }
        String heading = anchor.path("metadata").path("heading").asText("");
        int position = anchor.path("position").asInt();
        for (int i = 0; i < chunks.size(); i++) {
            ObjectNode current = chunks.get(i);
            ObjectNode full = chunkResult(current.path("id").asLong());
            if (full == null) continue;
            ObjectNode metadata = (ObjectNode) full.get("metadata");
            metadata.put("previousChunkId", i > 0 ? chunks.get(i - 1).path("id").asLong() : 0)
                    .put("nextChunkId", i + 1 < chunks.size() ? chunks.get(i + 1).path("id").asLong() : 0)
                    .put("sectionPath", metadata.path("heading").asText(""));
            boolean selected = Math.abs(current.path("position").asInt() - position) <= neighborWindow
                    || parentContext && full.path("metadata").path("heading").asText("").equals(heading);
            if (selected) out.add(full);
        }
        return out;
    }
    private static String ftsQuery(String query){String[] parts=query.toLowerCase().split("[^\\p{L}\\p{N}_]+");List<String> tokens=new ArrayList<>();for(String p:parts)if(!p.isBlank())tokens.add("\""+p.replace("\"","\"\"")+"\"");return String.join(" OR ",tokens);}

    private static JsonNode json(String text){try{return MAPPER.readTree(text==null||text.isBlank()?"{}":text);}catch(Exception e){return MAPPER.createObjectNode();}}
    private static IllegalStateException sql(Exception e){return new IllegalStateException("RAG DB: "+e.getMessage(),e);}
}
