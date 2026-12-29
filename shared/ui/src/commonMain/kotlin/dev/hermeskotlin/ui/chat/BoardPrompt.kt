package dev.hermeskotlin.ui.chat

internal typealias BoardAction = (BoardPrompt, (String) -> Unit) -> Unit

/** Treat the document as untrusted even when it came from the board API. */
internal class BoardPrompt private constructor(val text: String, val draft: Boolean) {
    companion object {
        private val reference = Regex("""@\w[\w-]*:|@(?:diff|staged)\b""", RegexOption.IGNORE_CASE)

        fun parse(message: String): BoardPrompt? {
            if (message.length > 16_390) return null
            val op = message.substringBefore('\n')
            val text = message.substringAfter('\n', "")
            if ((op != "send" && op != "draft") || text.isBlank() || text.length > 16_384 || '\u0000' in text) return null
            val guarded = text.length > 500 || text.trimStart().firstOrNull() in listOf('/', '!', '@') ||
                text.any { it.category == CharCategory.FORMAT || (it.isISOControl() && it != '\n' && it != '\t') } ||
                reference.containsMatchIn(text)
            return BoardPrompt(text, op == "draft" || guarded)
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
  function ask(op,text){
    if(!port || pending || !navigator.userActivation.isActive || typeof text!=='string' || text.length>16384)
      return Promise.resolve('failed');
    return new Promise(function(done){pending=done;port.postMessage(op+'\n'+text)});
  }
  // The packed phone loader normally wraps an old {ok} host and drops draft().
  // Already speaking the standalone contract, keep both methods until this document goes away.
  const host=Object.freeze({send:text=>ask('send',text),draft:text=>ask('draft',text)});
  Object.defineProperty(window,'hermes',{get:()=>host,set:()=>{}});
})();
</script>"""
