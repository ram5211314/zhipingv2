import { computed, nextTick, onBeforeUnmount, onMounted, ref } from 'vue'
import { ArrowRight, Check, ChevronDown, LockKeyhole, X } from 'lucide-vue-next'
import { api } from '../api'
import './interview.css'

const answersLimit = 1500
const pendingMessages = {
  open: '正在读取练习进度…',
  answer: '正在保存回答…',
  refresh: '正在同步最新进度…',
  restart: '正在开始新的练习…',
}

export default {
  components: { ArrowRight, Check, ChevronDown, LockKeyhole, X },
  props: ['applicationId', 'accountId'],
  emits: ['close'],
  setup(props, { emit }) {
    const dialog = ref(null)
    const nextHeading = ref(null)
    const restartCancel = ref(null)
    const restartButton = ref(null)
    const session = ref(null)
    const answer = ref('')
    const pending = ref('')
    const error = ref('')
    const notice = ref('')
    const showRestart = ref(false)
    const plan = computed(() => (session.value?.plan || []).map(topic => {
      const [name, ...focus] = topic.split(' · ')
      return { name, focus: focus.join(' · ') }
    }))
    let closed = false
    let generation = 0
    let checkingSession

    function clearPrivateContent(message) {
      generation++
      session.value = null
      answer.value = ''
      notice.value = ''
      showRestart.value = false
      error.value = message
    }

    function sessionMatches() {
      if (checkingSession) return checkingSession
      checkingSession = api('/session').then(({ user }) => {
        if (closed) return false
        if (user?.role === 'CANDIDATE' && user.id === props.accountId) return true
        clearPrivateContent('登录账号已变化，已清除面试内容。')
        window.location.reload()
        return false
      }).catch(err => {
        if (closed) return false
        clearPrivateContent('暂时无法确认登录账号，已清除面试内容。')
        if (err.status === 401 || err.status === 403) window.location.reload()
        return false
      }).finally(() => { checkingSession = null })
      return checkingSession
    }

    async function canApply(requestGeneration) {
      if (closed || requestGeneration !== generation) return false
      return await sessionMatches() && !closed && requestGeneration === generation
    }

    async function requestInterview(action) {
      if (pending.value) return
      const current = session.value
      const response = answer.value.trim()
      if (action === 'answer' && (!current || current.complete || !response || response.length > answersLimit)) return
      if (action === 'restart' && (!current?.complete || !showRestart.value)) return

      const scope = { application_id: props.applicationId }
      const payload = { ...scope }
      if (action !== 'open') {
        payload.session_id = current.session_id
        payload.revision = current.revision
        if (action === 'answer') payload.answer = response
        else payload.restart = true
      }

      const requestGeneration = generation
      pending.value = action
      error.value = ''
      notice.value = ''
      try {
        if (!await canApply(requestGeneration)) return
        let updated
        try {
          updated = await api('/ai/interview', 'POST', payload)
        } catch (err) {
          if (err.status !== 409 || action === 'open') throw err
          if (!await canApply(requestGeneration)) return
          session.value = null
          answer.value = ''
          showRestart.value = false
          pending.value = 'refresh'
          updated = await api('/ai/interview', 'POST', scope)
        }
        if (!await canApply(requestGeneration)) return
        if (pending.value === 'refresh') notice.value = '练习进度已更新，已同步到最新状态。'
        session.value = updated
        answer.value = ''
        showRestart.value = false
        if (action !== 'open') {
          await nextTick()
          nextHeading.value?.focus({ preventScroll: true })
          nextHeading.value?.scrollIntoView({ block: 'nearest' })
        }
      } catch (err) {
        if (closed || generation !== requestGeneration) return
        if (err.status === 401 || err.status === 403 || err.status === 404) {
          clearPrivateContent('当前账号无法访问这条投递的模拟面试。')
          if (err.status === 401 || err.status === 403) await sessionMatches()
        } else if (pending.value === 'refresh') {
          error.value = '练习进度已更新，暂时无法同步。请重新读取进度。'
        } else if (action === 'answer') {
          error.value = '暂时无法确认回答是否已保存。可以再次提交同一份回答。'
        } else if (action === 'restart') {
          error.value = '暂时无法确认是否已开始新练习。请重试。'
        } else {
          error.value = '暂时无法读取练习进度。请重试。'
        }
      } finally {
        pending.value = ''
      }
    }

    async function toggleRestart(show) {
      showRestart.value = show
      await nextTick()
      const button = show ? restartCancel.value : restartButton.value
      button?.focus()
    }

    function verifyOnReturn() {
      if (!document.hidden) sessionMatches()
    }

    function close() {
      closed = true
      dialog.value?.close()
      emit('close')
    }

    onMounted(() => {
      dialog.value.showModal()
      window.addEventListener('focus', verifyOnReturn)
      window.addEventListener('pageshow', verifyOnReturn)
      document.addEventListener('visibilitychange', verifyOnReturn)
      requestInterview('open')
    })

    onBeforeUnmount(() => {
      closed = true
      window.removeEventListener('focus', verifyOnReturn)
      window.removeEventListener('pageshow', verifyOnReturn)
      document.removeEventListener('visibilitychange', verifyOnReturn)
    })

    return {
      dialog, nextHeading, restartButton, restartCancel, session, plan, answer, pending, error, notice,
      showRestart, answersLimit, pendingMessages, requestInterview, toggleRestart, close,
    }
  },
  template: `
    <dialog class="zh-assist zh-interview" ref="dialog" aria-labelledby="zh-interview-title"
      @cancel.prevent="close" @keydown.esc.stop.prevent="close">
      <header>
        <div>
          <strong id="zh-interview-title">模拟面试</strong>
          <div class="zh-interview-privacy"><LockKeyhole :size="13" aria-hidden="true" /> 仅本人可见 · 本地规则反馈</div>
        </div>
        <button type="button" class="zh-interview-close" aria-label="关闭模拟面试" autofocus @click="close"><X :size="21" aria-hidden="true" /></button>
      </header>

      <section class="zh-interview-body" aria-label="模拟面试练习" tabindex="0">
        <template v-if="!session">
          <p v-if="pending" class="zh-interview-loading" role="status">{{pendingMessages[pending]}}</p>
          <div v-else-if="error" class="zh-interview-unavailable">
            <p class="zh-failure" role="alert">{{error}}</p>
            <button type="button" @click="requestInterview('open')">重新读取进度</button>
          </div>
        </template>
        <template v-else>
          <h2 class="zh-interview-job">{{session.title}}</h2>
          <p class="zh-interview-snapshot">
            <span v-if="session.resume_version != null">投递时的在线简历第 {{session.resume_version}} 版</span>
            <template v-if="session.attachment"><span v-if="session.resume_version != null" aria-hidden="true"> · </span><span>含投递附件</span></template>
            <span v-if="session.resume_version == null && !session.attachment">投递时未关联简历</span>
          </p>
          <ol class="zh-interview-plan" role="list" aria-label="三轮练习计划">
            <li v-for="(topic, i) in plan" :key="i"
              :aria-current="!session.complete && i + 1 === session.index ? 'step' : null"
              :data-state="session.complete || i + 1 < session.index ? 'done' : i + 1 === session.index ? 'active' : 'upcoming'">
              <span class="zh-interview-step-number" aria-hidden="true"><Check v-if="session.complete || i + 1 < session.index" :size="14" /> <template v-else>{{i + 1}}</template></span>
              <span class="zh-interview-step-label">
                <strong>{{topic.name}}</strong>
                <span v-if="topic.focus" class="zh-interview-step-focus">{{topic.focus}}</span>
              </span>
            </li>
          </ol>
          <p v-if="notice" class="zh-interview-notice" role="status">{{notice}}</p>

          <template v-if="!session.complete">
            <div class="zh-interview-current" :class="{'zh-interview-followup': session.followup}">
              <div class="zh-interview-round">第 {{session.index}} 题 / {{plan.length}} <span v-if="session.followup">追问</span></div>
              <h3 ref="nextHeading" class="zh-interview-question" tabindex="-1">{{session.next}}</h3>
            </div>
            <form class="zh-interview-compose" @submit.prevent="requestInterview('answer')">
              <div class="zh-interview-composer-heading">
                <label for="zh-interview-answer">你的回答</label>
                <span aria-hidden="true">{{answer.length}} / {{answersLimit}}</span>
              </div>
              <textarea id="zh-interview-answer" v-model="answer" rows="4" :maxlength="answersLimit" :readonly="Boolean(pending)"
                aria-describedby="zh-interview-save-note" autocomplete="off" placeholder="写下你会在面试中怎么回答" required></textarea>
              <p v-if="error" class="zh-failure" role="alert">{{error}}</p>
              <p v-else-if="pending" class="zh-interview-action-status" role="status">{{pendingMessages[pending]}}</p>
              <p id="zh-interview-save-note" class="zh-interview-save-note">只保存已提交的回答，之后可从投递进度继续。</p>
              <div class="zh-interview-actions">
                <button type="button" @click="close">稍后继续</button>
                <button class="zh-main" type="submit" :disabled="Boolean(pending) || !answer.trim()">提交回答 <ArrowRight :size="16" aria-hidden="true" /></button>
              </div>
            </form>
          </template>

          <div v-else class="zh-interview-report">
            <div class="zh-interview-report-heading">
              <span class="zh-interview-report-icon"><Check :size="20" aria-hidden="true" /></span>
              <div>
                <div class="zh-interview-round">练习已完成</div>
                <h3 ref="nextHeading" tabindex="-1">练习报告</h3>
              </div>
            </div>
            <template v-if="session.report">
              <p class="zh-interview-summary">{{session.report.summary}}</p>
              <div class="zh-interview-report-columns">
                <div v-if="session.report.strengths.length" class="zh-interview-report-card">
                  <h4>做得好的地方</h4>
                  <ul><li v-for="(item, i) in session.report.strengths" :key="i">{{item}}</li></ul>
                </div>
                <div v-if="session.report.suggestions.length" class="zh-interview-report-card">
                  <h4>下次可以改进</h4>
                  <ul><li v-for="(item, i) in session.report.suggestions" :key="i">{{item}}</li></ul>
                </div>
              </div>
            </template>
          </div>

          <div v-if="session.history.length" class="zh-interview-history">
            <h3>回答记录 <span>{{session.history.length}} 条</span></h3>
            <details v-for="(item, i) in session.history.slice().reverse()" :key="session.history.length - i" :open="i === 0">
              <summary>
                <span class="zh-interview-history-label">第 {{item.index}} 题<span v-if="item.followup"> · 追问</span></span>
                <span class="zh-interview-history-prompt">{{item.prompt}}</span>
                <ChevronDown :size="16" aria-hidden="true" />
              </summary>
              <dl>
                <dt>你的回答</dt><dd>{{item.answer}}</dd>
                <dt>练习反馈</dt><dd>{{item.feedback}}</dd>
              </dl>
            </details>
          </div>

          <div v-if="session.complete" class="zh-interview-restart">
            <p v-if="error" class="zh-failure" role="alert">{{error}}</p>
            <p v-else-if="pending" class="zh-interview-action-status" role="status">{{pendingMessages[pending]}}</p>
            <template v-if="showRestart">
              <p class="zh-interview-restart-note">重新开始会替换本次练习的回答和报告。</p>
              <div class="zh-interview-actions">
                <button type="button" ref="restartCancel" :disabled="Boolean(pending)" @click="toggleRestart(false)">取消</button>
                <button class="zh-main" type="button" :disabled="Boolean(pending)" @click="requestInterview('restart')">确认重新开始</button>
              </div>
            </template>
            <button v-else type="button" ref="restartButton" @click="toggleRestart(true)">再练一次</button>
          </div>
        </template>
      </section>
    </dialog>`,
}
