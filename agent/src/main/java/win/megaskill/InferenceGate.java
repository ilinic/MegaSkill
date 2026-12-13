package win.megaskill;

import java.util.concurrent.locks.*;

/** At most one model/tokenizer operation; queued foreground work wins at each boundary.
 * No application mutation or database lock is acquired while this gate is held. */
final class InferenceGate {
 private final ReentrantLock lock=new ReentrantLock(true);
 private final Condition changed=lock.newCondition();
 private boolean active;
 private int foreground;
 void enter(boolean priority){
  lock.lock();
  try{
   if(priority)foreground++;
   try{while(active||(!priority&&foreground>0))changed.awaitUninterruptibly();active=true;}
   finally{if(priority)foreground--;}
  }finally{lock.unlock();}
 }
 void leave(){lock.lock();try{active=false;changed.signalAll();}finally{lock.unlock();}}
 int waitingForeground(){lock.lock();try{return foreground;}finally{lock.unlock();}}
}
