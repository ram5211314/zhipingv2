import { ref, onMounted } from 'vue'
import { api } from '../api'
import './assistant.css'

export default {
  props: ['mode', 'job', 'resume', 'fileId'],
  emits: ['close', 'draft', 'saved'],
  setup(props, { emit }) {
    const titles = { match: '匹配依据', chat: '求职助手', parse: '简历解析', interview: '模拟面试' }
    const busy = ref(false)
    const changingDraft = ref(false)
    const error = ref('')
    const result = ref(null)
    const answer = ref('')
    const draft = ref(props.resume || '')
    const exchanges = ref([])
    const dialog = ref()
    function showResult(data) {
      result.value = data
      if (typeof data.draft === 'string') draft.value = data.draft
    }
    async function send(question = '') {
      if (busy.value) return
      busy.value = true
      error.value = ''
      try {
        const payload = { question: question.trim(), turn: 0 }
        if (props.mode === 'interview') {
          payload.application_id = props.job?.application_id || props.job?.id
          payload.turn = exchanges.value.length + Number(Boolean(result.value))
        } else if (props.mode === 'parse') {
          payload.resume = draft.value
          payload.file_id = props.fileId || undefined
        } else if (props.mode === 'match') {
          payload.job_id = props.job?.id
        }
        const data = await api('/ai/' + props.mode, 'POST', payload)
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
    async function restoreDraft() {
      busy.value = true
      error.value = ''
      try {
        const data = await api('/ai/draft')
        if (data.draft) showResult(data.draft)
      } catch (err) {
        error.value = err.message
      } finally {
        busy.value = false
      }
    }
    async function finishDraft(confirm) {
      if (busy.value || changingDraft.value) return
      const path = '/ai/draft/' + result.value.draft_id
      changingDraft.value = true
      error.value = ''
      try {
        if (confirm) {
          emit('saved', await api(path + '/confirm', 'POST', { content: draft.value }))
          emit('close')
        } else {
          await api(path, 'DELETE')
          result.value = null
          draft.value = props.resume || ''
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
    onMounted(() => {
      dialog.value.showModal()
      if (props.mode === 'parse' && !props.fileId) restoreDraft()
      else if (props.mode !== 'chat') send()
    })
    return { title: titles[props.mode], dialog, result, busy, changingDraft, draft, answer, error,
      send, exchanges, restart, finishDraft, expiryLabel }
  },
  template: `
    <dialog class="zh-assist" ref="dialog" @cancel.prevent="!changingDraft && $emit('close')"
      @keydown.esc.stop.prevent="!changingDraft && $emit('close')" :aria-label="title">
      <header><strong>{{title}}</strong><button aria-label="关闭助手" :disabled="changingDraft" @click="$emit('close')">×</button></header>
      <section>
        <p v-if="mode==='chat' && !exchanges.length">我能查你的投递进度和在招岗位。你可以选一个问题开始。</p>
        <div v-if="mode==='chat'" class="zh-examples">
          <button @click="send('我投的岗位到哪一步了？')">查看投递进度</button>
          <button @click="send('杭州有哪些前端岗位？')">杭州前端岗位</button>
        </div>
        <div v-for="(item,i) of exchanges" :key="i" class="zh-exchange">
          <b v-if="item.prompt">{{i+1}}. {{item.prompt}}</b>
          <p class="zh-reply">{{item.question}}</p><p>{{item.reply}}</p><p v-if="item.advice">{{item.advice}}</p>
        </div>
        <template v-if="result">
          <small>{{result.source}}</small>
          <a v-if="result.progress" href="#/applications" @click="$emit('close')">查看投递记录 →</a>
          <p v-if="result.notice">{{result.notice}}</p>
          <h3 v-if="mode==='match' || mode==='parse'">{{result.title}}</h3>
          <p v-if="result.requirements">{{result.requirements}}</p>
          <p v-if="mode==='match' || mode==='parse'">{{result.text}}</p>
          <p v-if="result.advice && !exchanges.length">{{result.advice}}</p>
          <div v-for="(row,i) of result.rows" :key="i" class="zh-evidence">
            <b>{{row.label}}</b> <span>{{row.state}}</span><p v-if="row.quote">{{row.quote}}</p>
          </div>
          <b v-if="result.next">第 {{exchanges.length + 1}} 题 · {{result.next}}</b>
          <div v-if="result.complete"><b>练习已完成</b><p>本次共回答三题，可在上方逐题回看反馈。</p><button @click="restart">再练一次</button></div>
        </template>
        <p v-if="busy || changingDraft" role="status">正在处理…</p>
        <p v-if="error" class="zh-failure" role="alert">{{error}}</p>
        <template v-if="mode==='parse'">
          <p v-if="result?.draft_id">解析结果保留至 {{expiryLabel(result.expires_at)}}。确认后将保存为在线简历。</p>
          <p v-else-if="result?.draft_storage_unavailable">暂时无法保存解析草稿，请在关闭前将结果带入简历编辑器。</p>
          <label for="zh-draft">{{result ? '核对并修改草稿' : '粘贴简历文字'}}</label>
          <textarea v-model="draft" id="zh-draft" rows="7" maxlength="12000" :disabled="busy || changingDraft"></textarea>
          <button v-if="!result" class="zh-main" :disabled="busy || (!fileId && !draft.trim())" @click="send()">解析简历</button>
          <template v-else-if="result.draft_id">
            <button class="zh-main" :disabled="changingDraft || !draft.trim()" @click="finishDraft(true)">确认保存到在线简历</button>
            <button type="button" :disabled="changingDraft" @click="finishDraft(false)">丢弃草稿</button>
          </template>
          <button v-else class="zh-main" :disabled="!draft.trim()" @click="$emit('draft',draft);$emit('close')">带入简历编辑器</button>
        </template>
        <form v-if="mode==='chat'||result?.next" @submit.prevent="send(answer)">
          <textarea v-model="answer" rows="3" :placeholder="mode==='chat'?'输入求职问题':'输入你的回答'" maxlength="1500" required></textarea>
          <button class="zh-main" :disabled="busy||!answer.trim()">{{mode==='chat'?'发送':'提交回答'}}</button>
        </form>
      </section>
    </dialog>`,
}
