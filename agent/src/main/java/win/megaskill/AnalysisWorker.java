package win.megaskill;

import java.nio.file.Path;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.BiConsumer;

/** Background document-card organization (1 call per document revision). */
final class AnalysisWorker implements AutoCloseable {
    private final History history;
    private final FolderSettings folders;
    private final Path home;
    private final Embedder embeddings;
    private final BiConsumer<String,String> onCardUpdated;
    private final ScheduledExecutorService executor=Executors.newSingleThreadScheduledExecutor(r->{
        Thread t=new Thread(r,"megaskill-local-analysis");t.setDaemon(true);t.setPriority(Thread.MIN_PRIORITY);return t;
    });
    private final AtomicReference<LocalModel> model=new AtomicReference<>();
    private volatile Thread active;
    private volatile boolean closed;
    private volatile String status="Disabled";
    private volatile long retryAt;
    AnalysisWorker(History h,FolderSettings f,Path home){
        this(h,f,home,null,(s,p)->{});
    }
    AnalysisWorker(History h,FolderSettings f,Path home,Embedder embeddings,BiConsumer<String,String> onCardUpdated){
        history=h;folders=f;this.home=home;this.embeddings=embeddings;
        this.onCardUpdated=onCardUpdated!=null?onCardUpdated:(s,p)->{};
        executor.scheduleWithFixedDelay(this::tick,1,2,TimeUnit.SECONDS);
    }
    String status(){return status;}
    static boolean interesting(String text){
        String trimmed=text.strip();
        if(trimmed.startsWith("#")&&!trimmed.contains("\n"))return false;
        String s=trimmed.toLowerCase(Locale.ROOT);
        return s.length()>=25&&java.util.regex.Pattern.compile(
            "hypothes|experiment|propos|design|decision|result|limit|bottleneck|failed|verified|benchmark|гипотез|эксперимент|предлаг|предлож|решени|результат|огранич|провер|опровер|архитектур|иде[яиюй]").matcher(s).find();
    }
    void settingsChanged(){
        retryAt=0;
        if(!folders.get().localModel()){
            status="Disabled";
            LocalModel m=model.getAndSet(null);if(m!=null)m.close();
            Thread t=active;if(t!=null)t.interrupt();
        }
    }
    private void tick(){
        if(closed)return;
        active=Thread.currentThread();
        try{
            if(!folders.get().localModel()){status="Disabled";return;}
            if(!LocalModel.supported()){status="Unavailable on this platform";return;}
            if(System.currentTimeMillis()<retryAt){
                LocalModel idle=model.get();if(idle!=null)idle.stopIfIdle(LocalModel.IDLE_UNLOAD_MS);
                return;
            }
            var cfg=folders.get();
            List<String> analysisFolders=cfg.localModelFolders()?cfg.sources().stream().map(FolderSettings.Source::id).toList():List.of();
            var job=history.nextCardJob(analysisFolders);
            if(job==null){
                status="Up to date";
                LocalModel idle=model.get();if(idle!=null)idle.stopIfIdle(LocalModel.IDLE_UNLOAD_MS);
                return;
            }
            if(closed||!folders.get().localModel()||Thread.currentThread().isInterrupted())return;
            if(job.skill().startsWith(FolderSettings.PREFIX)&&folders.get().get(job.skill())==null)return;
            LocalModel.CardDraft draft;
            if(job.sample().isBlank()){
                draft=new LocalModel.CardDraft(History.inferHeuristicType(job.path()),"", "Empty document: "+job.path(),List.of(),job.path());
            }else{
                status="Organizing documents (first use downloads the model)";
                LocalModel m=model.updateAndGet(old->old==null?new LocalModel(home):old);
                if(!folders.get().localModel()||closed)return;
                try(var trace=PerfLog.background("analysis.local","");var span=PerfLog.span("analysis.card");var watch=PerfLog.watch("analysis.card")){
                    draft=m.extractCard(job.path(),job.sample());
                }catch(IllegalArgumentException badOutput){
                    history.deferDocumentCard(job);
                    status="Card deferred: invalid model output";
                    return;
                }
            }
            float[] cardVector=null;
            if(embeddings!=null&&!job.sample().isBlank()){
                StringBuilder cardText=new StringBuilder();
                cardText.append('[').append(draft.docType()).append("] ");
                if(!draft.topic().isBlank())cardText.append(draft.topic()).append(". ");
                cardText.append(draft.summary());
                if(!draft.terms().isEmpty())cardText.append(' ').append(String.join(", ",draft.terms()));
                cardVector=embeddings.embedBackground(List.of("passage: "+cardText),
                    ()->closed||!folders.get().localModel()||Thread.currentThread().isInterrupted()).getFirst();
            }
            if(closed||!folders.get().localModel()||Thread.currentThread().isInterrupted())return;
            if(history.saveDocumentCard(job,draft,cardVector)==0)return;
            onCardUpdated.accept(job.skill(),job.path());

            // A document that declares itself SUPERSEDED is never the newer version of anything.
            if(cardVector!=null&&!job.sample().isBlank()&&!history.explicitlySuperseded(job.document())){
                LocalModel m=model.get();
                if(m!=null){
                    for(var cand:history.findSupersedeCandidates(job.document(),job.revision(),job.skill(),job.path(),draft.docType(),cardVector,2)){
                        if(closed||!folders.get().localModel()||Thread.currentThread().isInterrupted())break;
                        try(var trace=PerfLog.background("analysis.local","");var span=PerfLog.span("analysis.supersede");var watch=PerfLog.watch("analysis.supersede")){
                            String reason=m.checkSupersede(cand.path(),cand.summary(),job.path(),draft.summary());
                            if(reason!=null&&history.markSuperseded(cand.document(),job.document(),job.path(),reason)){
                                onCardUpdated.accept(job.skill(),cand.path());
                            }
                        }catch(IllegalArgumentException ignored){}
                    }
                }
            }
            status="Organizing documents";
        }catch(InterruptedException e){Thread.currentThread().interrupt();}
        catch(Exception e){
            if(!closed&&folders.get().localModel()){
                status="Retry pending: "+e.getClass().getSimpleName();retryAt=System.currentTimeMillis()+60_000;
                // A failed job is retained. Don't log any excerpt or generated text.
                System.err.println("Local analysis will retry ("+e.getClass().getSimpleName()+")");
                LocalModel m=model.getAndSet(null);if(m!=null)m.close();
            }
        }finally{active=null;}
    }
    @Override public void close(){
        closed=true;LocalModel m=model.getAndSet(null);if(m!=null)m.close();executor.shutdownNow();
        try{executor.awaitTermination(10,TimeUnit.SECONDS);}catch(InterruptedException e){Thread.currentThread().interrupt();}
    }
}
