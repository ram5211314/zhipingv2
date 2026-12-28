import { computed, nextTick, ref, onBeforeUnmount, onMounted } from 'vue'
import { api } from '../api'
import './assistant.css'

const tasksPath = '/ai/parse/tasks'
const taskPollDelay = 1200
const taskMessages = {
  QUEUED: '附件解析已排队。关闭面板后，可从 AI 简历解析入口继续查看。',
  RUNNING: '正在读取并解析附件。关闭面板后，可从 AI 简历解析入口继续查看。',
}

const expiredChatNotice = '出处已更新或无法查看。请重新查询。'
const chatReference = ({ kind, id, version }) => ({ kind, id, version })
const sameChatReference = (first, second) =>
  first.kind === second.kind && first.id === second.id && first.version === second.version

export default {
  props: ['mode', 'job', 'resume', 'fileId', 'accountId'],
  emits: ['close', 'draft', 'saved', 'citation'],
  setup(props, { emit }) {
    const titles = { match: '匹配依据', chat: '求职助手', parse: '简历解析', interview: '模拟面试' }
    const busy = ref(false)
    const changingDraft = ref(false)
    const error = ref('')
    const result = ref(null)
    const answer = ref('')
    const draft = ref(props.resume || '')
    const exchanges = ref([])
    const chatExchanges = ref([])
    const chatContext = ref(null)
    const chatQuestion = ref(null)
    const chatLog = ref(null)
    const openingCitation = ref(false)
    const verifications = new Map()
    let checkingSession
    let chatGeneration = 0
    let nextChatId = 0
    const dialog = ref()
    const attachmentId = ref(props.fileId || null)
    const task = ref(null)
    const taskStatus = computed(() => taskMessages[task.value?.status])
    const canConfirmDraft = computed(() => Boolean(result.value?.draft_id || task.value?.status === 'SUCCEEDED'))
    const latestTaskUnavailable = ref(false)
    let asyncEnabled = true
    let pollTimer
    let closed = false

    function showResult(data) {
      result.value = data
      if (typeof data.draft === 'string') draft.value = data.draft
    }

    function reviewTask(data) {
      if (closed) return
      task.value = data
      attachmentId.value = data.file_id
      if (taskStatus.value) {
        pollTimer = setTimeout(refreshTask, taskPollDelay)
      } else if (data.status === 'SUCCEEDED' && data.result) {
        showResult(data.result)
      } else {
        error.value = data.error || '这次附件解析已结束。请重新解析附件。'
      }
    }

    async function refreshTask() {
      const id = task.value.id
      error.value = ''
      try {
        const data = await api(tasksPath + '/' + id)
        if (task.value?.id === id) reviewTask(data)
      } catch (err) {
        if (closed || task.value?.id !== id) return
        if (err.status === 404 || err.status === 501) {
          task.value = null
          asyncEnabled = err.status !== 501
          error.value = '无法继续查看这次任务。请重新解析附件。'
        } else {
          error.value = err.message
        }
      }
    }

    async function send(question = '') {
      if (busy.value) return
      busy.value = true
      error.value = ''
      latestTaskUnavailable.value = false
      try {
        const payload = { question: question.trim(), turn: 0 }
        if (props.mode === 'interview') {
          payload.application_id = props.job?.application_id || props.job?.id
          payload.turn = exchanges.value.length + Number(Boolean(result.value))
        } else if (props.mode === 'parse') {
          if (attachmentId.value && asyncEnabled) {
            try {
              reviewTask(await api(tasksPath, 'POST', { file_id: attachmentId.value }))
              return
            } catch (err) {
              if (err.status !== 501 || closed) throw err
              asyncEnabled = false
              task.value = null
            }
          }
          payload.resume = draft.value
          payload.file_id = attachmentId.value || undefined
        } else if (props.mode === 'match') {
          payload.job_id = props.job?.id
        }
        const data = await api('/ai/' + props.mode, 'POST', payload)
        if (closed) return
        if (data.draft_superseded) {
          error.value = '已处理更新的解析请求。请关闭后从 AI 简历解析入口查看当前草稿。'
          return
        }
        if (question.trim()) {
          exchanges.value.push({ prompt: result.value?.next, question, reply: data.text, advice: data.advice })
        }
        showResult(data)
        answer.value = ''
      } catch (err) {
        error.value = err.message
      } finally {
        busy.value = false
      }
    }

    function expireChat(item) {
      if (chatContext.value && item.citations.some(citation => sameChatReference(citation, chatContext.value))) {
        chatContext.value = null
      }
      item.status = 'expired'
      item.text = ''
      item.source = ''
      item.citations = []
    }

    function clearChat() {
      chatGeneration++
      chatExchanges.value = []
      chatContext.value = null
      answer.value = ''
      error.value = '登录状态或访问权限已变化，已清除问答。请重新登录后再查询。'
    }

    // A different tab can replace the session cookie even for a conversation without citations.
    function sessionMatches() {
      if (checkingSession) return checkingSession
      checkingSession = api('/session').then(({ user }) => {
        if (closed) return false
        if (user?.role === 'CANDIDATE' && user.id === props.accountId) return true
        clearChat()
        window.location.reload()
        return false
      }).catch(err => {
        if (closed) return false
        clearChat()
        if (err.status === 401 || err.status === 403) window.location.reload()
        else error.value = '暂时无法确认账号，已清除本次问答。请稍后重试。'
        return false
      }).finally(() => { checkingSession = null })
      return checkingSession
    }

    async function sendChat(question = answer.value, context = chatContext.value) {
      if (busy.value || openingCitation.value || !question.trim()) return
      const generation = chatGeneration
      const payload = { question: question.trim() }
      const submittedDraft = answer.value
      if (context) payload.context = chatReference(context)
      busy.value = true
      error.value = ''
      try {
        if (!await sessionMatches() || generation !== chatGeneration) return
        const data = await api('/ai/chat', 'POST', payload)
        if (!await sessionMatches()) return
        if (closed || generation !== chatGeneration) return
        chatExchanges.value.push({
          id: ++nextChatId,
          question: payload.question,
          text: data.text,
          source: data.source,
          citations: Array.isArray(data.citations) ? data.citations : [],
          status: 'ready',
        })
        if (chatExchanges.value.length > 8) chatExchanges.value.shift()
        if (context && !chatExchanges.value.some(item => item.citations.some(c => sameChatReference(c, context)))) {
          chatContext.value = null
        }
        if (answer.value === submittedDraft) answer.value = ''
        await nextTick()
        chatLog.value?.lastElementChild?.scrollIntoView({ block: 'start' })
      } catch (err) {
        if (closed || generation !== chatGeneration) return
        if (err.status === 401 || err.status === 403) {
          clearChat()
        } else if (err.status === 409 && context) {
          for (const item of chatExchanges.value) {
            if (item.citations.some(citation => sameChatReference(citation, context))) expireChat(item)
          }
          error.value = expiredChatNotice
        } else {
          error.value = '暂时无法查询，请稍后重试。'
        }
      } finally {
        busy.value = false
      }
    }

    function sendExample(question) {
      chatContext.value = null
      return sendChat(question)
    }

    function selectChatContext(citation) {
      chatContext.value = citation
      chatQuestion.value?.focus()
    }

    function verifyChatItem(item) {
      if (item.status === 'expired') return false
      if (verifications.has(item.id)) return verifications.get(item.id)
      const generation = chatGeneration
      const verify = async () => {
        try {
          const data = await api('/ai/chat/verify', 'POST', { citations: item.citations.map(chatReference) })
          if (closed || generation !== chatGeneration || item.status === 'expired') return false
          if (data.valid !== true) throw new Error('未能核实出处')
          item.status = 'ready'
          return true
        } catch (err) {
          if (closed || generation !== chatGeneration || item.status === 'expired') return false
          if (err.status === 401 || err.status === 403) clearChat()
          else if (err.status === 409) expireChat(item)
          else item.status = 'unverified'
          return false
        } finally {
          verifications.delete(item.id)
        }
      }
      const pending = verify()
      verifications.set(item.id, pending)
      return pending
    }

    async function verifyChatOnFocus(event) {
      if (document.hidden || (event.type === 'focusin' && dialog.value?.contains(event.relatedTarget))) return
      if (!await sessionMatches()) return
      for (const item of chatExchanges.value) {
        if (item.citations.length) verifyChatItem(item)
      }
    }

    async function openChatCitation(item, citation) {
      if (openingCitation.value) return
      const generation = chatGeneration
      openingCitation.value = true
      try {
        if (await sessionMatches() && await verifyChatItem(item) && !closed && generation === chatGeneration && item.status === 'ready') {
          dialog.value.close()
          emit('citation', chatReference(citation))
          emit('close')
        }
      } finally {
        openingCitation.value = false
      }
    }

    async function openParse() {
      busy.value = true
      error.value = ''
      latestTaskUnavailable.value = false
      try {
        const filter = attachmentId.value ? '?file_id=' + encodeURIComponent(attachmentId.value) : ''
        reviewTask(await api(tasksPath + '/latest' + filter))
        return
      } catch (err) {
        if (closed) return
        if (err.status === 501) asyncEnabled = false
        else if (err.status !== 404) {
          latestTaskUnavailable.value = true
          error.value = err.message
          return
        }
      } finally {
        busy.value = false
      }
      if (attachmentId.value) await send()
      else await restoreDraft()
    }

    async function restoreDraft() {
      busy.value = true
      error.value = ''
      try {
        const data = await api('/ai/draft')
        if (!closed && data.draft) showResult(data.draft)
      } catch (err) {
        error.value = err.message
      } finally {
        busy.value = false
      }
    }

    function useTextParse() {
      clearTimeout(pollTimer)
      attachmentId.value = null
      task.value = null
      result.value = null
      draft.value = props.resume || ''
      latestTaskUnavailable.value = false
      return restoreDraft()
    }

    async function finishDraft(confirm) {
      if (busy.value || changingDraft.value) return
      const asyncTask = task.value
      const path = asyncTask ? tasksPath + '/' + asyncTask.id : '/ai/draft/' + result.value.draft_id
      changingDraft.value = true
      error.value = ''
      try {
        if (confirm) {
          emit('saved', await api(path + '/confirm', 'POST', { content: draft.value }))
          emit('close')
        } else {
          await api(path, 'DELETE')
          task.value = null
          result.value = null
          draft.value = props.resume || ''
          if (asyncTask && !props.fileId) await useTextParse()
        }
      } catch (err) {
        error.value = err.message
      } finally {
        changingDraft.value = false
      }
    }
    function expiryLabel(expiresAt) {
      return new Date(expiresAt).toLocaleString('zh-CN', { dateStyle: 'short', timeStyle: 'short' })
    }
    function restart() {
      exchanges.value = []
      result.value = null
      send()
    }
    function requestClose() {
      if (changingDraft.value) return
      if (props.mode === 'match' || props.mode === 'chat') dialog.value.close()
      emit('close')
    }
    onMounted(() => {
      dialog.value.showModal()
      if (props.mode === 'chat') {
        window.addEventListener('focus', verifyChatOnFocus)
        window.addEventListener('pageshow', verifyChatOnFocus)
        document.addEventListener('visibilitychange', verifyChatOnFocus)
      } else if (props.mode === 'parse') openParse()
      else send()
    })
    onBeforeUnmount(() => {
      closed = true
      clearTimeout(pollTimer)
      window.removeEventListener('focus', verifyChatOnFocus)
      window.removeEventListener('pageshow', verifyChatOnFocus)
      document.removeEventListener('visibilitychange', verifyChatOnFocus)
    })
    return { title: titles[props.mode], dialog, result, busy, changingDraft, draft, answer, error,
      send, exchanges, restart, finishDraft, expiryLabel, attachmentId, taskStatus, canConfirmDraft,
      latestTaskUnavailable, openParse, refreshTask, useTextParse, requestClose, expiredChatNotice,
      chatExchanges, chatContext, chatQuestion, chatLog, openingCitation, sendChat, sendExample,
      selectChatContext, verifyChatItem, verifyChatOnFocus, openChatCitation, sameChatReference }
  },
  template: `
    <dialog class="zh-assist" :class="{'zh-assist-match': mode==='match', 'zh-assist-chat': mode==='chat'}" ref="dialog"
      @cancel.prevent="requestClose" @keydown.esc.stop.prevent="requestClose"
      @focusin="mode==='chat' && verifyChatOnFocus($event)" :aria-label="title">
      <header><strong>{{title}}</strong><button type="button" :aria-label="mode==='match' ? '关闭匹配依据' : '关闭助手'"
        :autofocus="mode==='match' || mode==='chat'" :disabled="changingDraft" @click="requestClose">×</button></header>
      <template v-if="mode==='chat'">
        <section ref="chatLog" class="zh-chat-log" role="log" aria-label="求职问答" tabindex="0">
          <p v-if="!chatExchanges.length" class="zh-chat-intro">可以问自己的投递进度和公开在招的职位。</p>
          <article v-for="item in chatExchanges" :key="item.id" class="zh-chat-exchange">
            <p class="zh-reply">{{item.question}}</p>
            <p v-if="item.status==='expired'" class="zh-chat-notice zh-chat-expired" role="status">{{expiredChatNotice}}</p>
            <div v-else-if="item.status==='unverified'" class="zh-chat-notice" role="status">
              <p>暂时无法核对出处。请重试。</p>
              <button type="button" @click="verifyChatItem(item)">重新核对</button>
            </div>
            <template v-else>
              <p class="zh-chat-answer">{{item.text}}</p>
              <small v-if="item.source" class="zh-chat-source">{{item.source}}</small>
              <ol v-if="item.citations.length" class="zh-chat-citations" aria-label="回答出处" role="list">
                <li v-for="(citation, i) in item.citations" :key="citation.kind + ':' + citation.id" class="zh-chat-citation">
                  <button type="button" class="zh-chat-open-citation" :disabled="openingCitation" @click="openChatCitation(item, citation)">
                    <span>[{{i + 1}}] {{citation.title}}</span>
                    <small>{{citation.company}} · {{citation.kind === 'application' ? '查看投递记录' : '查看职位'}}</small>
                  </button>
                  <button type="button" class="zh-chat-follow" :aria-label="'追问 ' + citation.title" :disabled="busy || openingCitation"
                    :aria-pressed="Boolean(chatContext && sameChatReference(chatContext, citation))" @click="selectChatContext(citation)">追问</button>
                </li>
              </ol>
            </template>
          </article>
        </section>
        <form class="zh-chat-compose" @submit.prevent="sendChat()">
          <p v-if="busy || openingCitation" class="zh-chat-request" role="status">{{openingCitation ? '正在核对出处…' : '正在查询…'}}</p>
          <p v-if="error" class="zh-failure" role="alert">{{error}}</p>
          <div class="zh-examples">
            <button type="button" :disabled="busy || openingCitation" @click="sendExample('我投的岗位到哪一步了？')">查看投递进度</button>
            <button type="button" :disabled="busy || openingCitation" @click="sendExample('杭州有哪些前端岗位？')">杭州前端岗位</button>
          </div>
          <div v-if="chatContext" class="zh-chat-context">
            <p role="status">正在追问 {{chatContext.title}} · {{chatContext.company}}</p>
            <button type="button" :disabled="busy || openingCitation" @click="chatContext = null">清除选择</button>
          </div>
          <div class="zh-chat-input">
            <textarea ref="chatQuestion" v-model="answer" rows="2" autocomplete="off" aria-label="输入求职问题" placeholder="输入求职问题" maxlength="1500" required></textarea>
            <button class="zh-main" type="submit" :disabled="busy || openingCitation || !answer.trim()">发送</button>
          </div>
        </form>
      </template>
      <section v-else :tabindex="mode==='match' ? 0 : null" :aria-label="mode==='match' ? '匹配结果' : null">
        <div v-if="mode==='match'" role="status">
          <p v-if="busy">正在核对简历与职位要求…</p>
          <span v-else-if="result" class="zh-match-announcement">匹配依据已加载。</span>
        </div>
        <div v-for="(item,i) of exchanges" :key="i" class="zh-exchange">
          <b v-if="item.prompt">{{i+1}}. {{item.prompt}}</b>
          <p class="zh-reply">{{item.question}}</p><p>{{item.reply}}</p><p v-if="item.advice">{{item.advice}}</p>
        </div>
        <template v-if="mode==='match' && result">
          <h2 class="zh-match-title">{{result.title}}</h2>
          <dl v-if="result.version != null || result.source" class="zh-match-meta">
            <div v-if="result.version != null"><dt>在线简历版本</dt><dd>{{result.version}}</dd></div>
            <div v-if="result.source"><dt>分析来源</dt><dd>{{result.source}}</dd></div>
          </dl>
          <p v-if="result.notice">{{result.notice}}</p>
          <p v-if="result.text">{{result.text}}</p>

          <div v-if="result.groups?.length" class="zh-match-block">
            <h3>技能条件组</h3>
            <ul class="zh-match-list" role="list">
              <li v-for="(group,i) of result.groups" :key="i" class="zh-match-card">
                <div class="zh-match-heading">
                  <strong>{{group.operator === 'ANY' ? '任选其一' : '需全部满足'}}</strong>
                  <span class="zh-match-state" :data-state="group.state">{{group.state}}</span>
                </div>
                <p>{{group.labels.join(group.operator === 'ANY' ? ' 或 ' : ' 且 ')}}</p>
              </li>
            </ul>
          </div>

          <div class="zh-match-block">
            <h3>逐项技能依据</h3>
            <ul v-if="result.rows?.length" class="zh-match-list" role="list">
              <li v-for="(row,i) of result.rows" :key="i" class="zh-match-card">
                <div class="zh-match-heading">
                  <strong>{{row.label}}</strong>
                  <span v-if="row.state" class="zh-match-state" :data-state="row.state">{{row.state}}</span>
                </div>
                <p v-if="row.state==='待核实'" class="zh-match-hint">请结合实际经历核对这项技能。</p>
                <ul v-if="row.citations?.length" class="zh-match-list zh-match-citations" role="list">
                  <li v-for="(citation,j) of row.citations" :key="j">
                    <figure class="zh-match-quote">
                      <figcaption>在线简历第 {{citation.line}} 行</figcaption>
                      <blockquote>{{citation.quote}}</blockquote>
                    </figure>
                  </li>
                </ul>
                <figure v-else-if="row.quote" class="zh-match-quote">
                  <figcaption>简历原文摘录</figcaption>
                  <blockquote>{{row.quote}}</blockquote>
                </figure>
                <p v-else class="zh-match-hint">{{row.state === '未提及' ? '当前简历未找到这项技能的可引用原文。' : '暂无可引用的简历原文。'}}</p>
              </li>
            </ul>
            <p v-else class="zh-match-hint">暂无逐项技能结果。</p>
          </div>

          <div v-if="result.requirements" class="zh-match-block">
            <h3>职位任职要求</h3>
            <p>{{result.requirements}}</p>
          </div>
          <p v-if="result.advice">{{result.advice}}</p>
        </template>
        <template v-else-if="result">
          <small>{{result.source}}</small>
          <p v-if="result.notice">{{result.notice}}</p>
          <h3 v-if="mode==='parse'">{{result.title}}</h3>
          <p v-if="result.requirements">{{result.requirements}}</p>
          <p v-if="mode==='parse'">{{result.text}}</p>
          <p v-if="result.advice && !exchanges.length">{{result.advice}}</p>
          <div v-for="(row,i) of result.rows" :key="i" class="zh-evidence">
            <b>{{row.label}}</b> <span>{{row.state}}</span><p v-if="row.quote">{{row.quote}}</p>
          </div>
          <b v-if="result.next">第 {{exchanges.length + 1}} 题 · {{result.next}}</b>
          <div v-if="result.complete"><b>练习已完成</b><p>本次共回答三题，可在上方逐题回看反馈。</p><button @click="restart">再练一次</button></div>
        </template>
        <p v-if="mode!=='match' && (busy || changingDraft)" role="status">正在处理…</p>
        <p v-if="error" class="zh-failure" role="alert">{{error}}</p>
        <template v-if="mode==='parse'">
          <p v-if="taskStatus && !error" role="status">{{taskStatus}}</p>
          <p v-if="result && canConfirmDraft">解析结果保留至 {{expiryLabel(result.expires_at)}}。确认后将保存为在线简历。</p>
          <p v-else-if="result?.draft_storage_unavailable">暂时无法保存解析草稿，请在关闭前将结果带入简历编辑器。</p>
          <template v-if="result || (!attachmentId && !latestTaskUnavailable)">
            <label for="zh-draft">{{result ? '核对并修改草稿' : '粘贴简历文字'}}</label>
            <textarea v-model="draft" id="zh-draft" rows="7" maxlength="12000" :disabled="busy || changingDraft"></textarea>
          </template>
          <button v-if="latestTaskUnavailable" class="zh-main" :disabled="busy" @click="openParse">重新查询附件解析任务</button>
          <button v-else-if="taskStatus && error" class="zh-main" @click="refreshTask">继续查询</button>
          <button v-else-if="!result && !taskStatus" class="zh-main" :disabled="busy || (!attachmentId && !draft.trim())" @click="send()">{{attachmentId ? (error ? '重试附件解析' : '解析附件') : '解析简历'}}</button>
          <template v-else-if="result && canConfirmDraft">
            <button class="zh-main" :disabled="changingDraft || !draft.trim()" @click="finishDraft(true)">确认保存到在线简历</button>
            <button type="button" :disabled="changingDraft" @click="finishDraft(false)">丢弃草稿</button>
          </template>
          <button v-else-if="result" class="zh-main" :disabled="!draft.trim()" @click="$emit('draft',draft);$emit('close')">带入简历编辑器</button>
          <button v-if="!fileId && (latestTaskUnavailable || attachmentId)"
            type="button" :disabled="busy || changingDraft" @click="useTextParse">粘贴文字解析</button>
        </template>
        <form v-if="result?.next" @submit.prevent="send(answer)">
          <textarea v-model="answer" rows="3" placeholder="输入你的回答" maxlength="1500" required></textarea>
          <button class="zh-main" :disabled="busy||!answer.trim()">提交回答</button>
        </form>
      </section>
    </dialog>`,
}
