import { computed, ref, onBeforeUnmount, onMounted } from 'vue'
import { api } from '../api'
import './assistant.css'

const tasksPath = '/ai/parse/tasks'
const taskPollDelay = 1200
const taskMessages = {
  QUEUED: '附件解析已排队。关闭面板后，可从 AI 简历解析入口继续查看。',
  RUNNING: '正在读取并解析附件。关闭面板后，可从 AI 简历解析入口继续查看。',
}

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
      if (props.mode === 'match') dialog.value.close()
      emit('close')
    }
    onMounted(() => {
      dialog.value.showModal()
      if (props.mode === 'parse') openParse()
      else if (props.mode !== 'chat') send()
    })
    onBeforeUnmount(() => {
      closed = true
      clearTimeout(pollTimer)
    })
    return { title: titles[props.mode], dialog, result, busy, changingDraft, draft, answer, error,
      send, exchanges, restart, finishDraft, expiryLabel, attachmentId, taskStatus, canConfirmDraft,
      latestTaskUnavailable, openParse, refreshTask, useTextParse, requestClose }
  },
  template: `
    <dialog class="zh-assist" :class="{'zh-assist-match': mode==='match'}" ref="dialog"
      @cancel.prevent="requestClose" @keydown.esc.stop.prevent="requestClose" :aria-label="title">
      <header><strong>{{title}}</strong><button type="button" :aria-label="mode==='match' ? '关闭匹配依据' : '关闭助手'"
        :autofocus="mode==='match'" :disabled="changingDraft" @click="requestClose">×</button></header>
      <section :tabindex="mode==='match' ? 0 : null" :aria-label="mode==='match' ? '匹配结果' : null">
        <div v-if="mode==='match'" role="status">
          <p v-if="busy">正在核对简历与职位要求…</p>
          <span v-else-if="result" class="zh-match-announcement">匹配依据已加载。</span>
        </div>
        <p v-if="mode==='chat' && !exchanges.length">我能查你的投递进度和在招岗位。你可以选一个问题开始。</p>
        <div v-if="mode==='chat'" class="zh-examples">
          <button @click="send('我投的岗位到哪一步了？')">查看投递进度</button>
          <button @click="send('杭州有哪些前端岗位？')">杭州前端岗位</button>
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
          <a v-if="result.progress" href="#/applications" @click="$emit('close')">查看投递记录 →</a>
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
        <form v-if="mode==='chat'||result?.next" @submit.prevent="send(answer)">
          <textarea v-model="answer" rows="3" :placeholder="mode==='chat'?'输入求职问题':'输入你的回答'" maxlength="1500" required></textarea>
          <button class="zh-main" :disabled="busy||!answer.trim()">{{mode==='chat'?'发送':'提交回答'}}</button>
        </form>
      </section>
    </dialog>`,
}
