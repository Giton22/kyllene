package dev.hermeskotlin.ui.chat

internal typealias BoardAction = (BoardPrompt) -> String

/** The port accepts drafts only, even from a document that bypasses our JS adapter. */
internal class BoardPrompt private constructor(val text: String) {
    companion object {
        fun parse(message: String): BoardPrompt? {
            if (!message.startsWith("draft\n") || message.length > 16_390) return null
            val text = message.removePrefix("draft\n")
            if (text.isBlank() || '\u0000' in text) return null
            return BoardPrompt(text)
        }
    }
}

// The only port goes to the isolated iframe. No gateway, session identifiers or native objects cross it.
internal const val BOARD_RELAY = """<script>
addEventListener('message',function(e){
  if(e.source!==null || e.data!=='ky-board' || e.ports.length!==1)return;
  document.querySelector('iframe').contentWindow.postMessage('ky-board','*',[e.ports[0]]);
});
</script>"""

internal const val BOARD_ACTIONS = """<script>
(function(){
  let port, pending;
  addEventListener('message',function(e){
    if(port || e.source!==parent || e.data!=='ky-board' || e.ports.length!==1)return;
    port=e.ports[0];
    port.onmessage=function(reply){
      const finish=pending; pending=null;
      if(finish)finish(reply.data);
    };
  });
  function draft(text){
    if(!port || pending || !navigator.userActivation.isActive || typeof text!=='string' || text.length>16384)
      return Promise.resolve('failed');
    return new Promise(function(done){pending=done;port.postMessage('draft\n'+text)});
  }
  // The packed phone loader normally wraps an old {ok} host and drops draft().
  // Already speaking the standalone contract, keep both methods until this document goes away.
  const host=Object.freeze({send:draft,draft});
  Object.defineProperty(window,'hermes',{get:()=>host,set:()=>{}});
})();
</script>"""
