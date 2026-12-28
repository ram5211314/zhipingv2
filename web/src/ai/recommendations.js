import { FileSearch, Sparkles, X } from 'lucide-vue-next'
import { computed, nextTick, onBeforeUnmount, onMounted, ref } from 'vue'
import { api } from '../api'
import './recommendations.css'

const filterLabels = {
  city: '城市', district: '区县', experience: '工作经验',
  education: '学历要求', category: '职位分类', channel: '招聘类型',
}
const searchSources = {
  local: '本地语义检索', elasticsearch: 'Elasticsearch 语义检索',
  unavailable: '语义检索暂不可用，已使用关键词检索', unused: '本次使用关键词检索',
}
const evidenceStates = { 有原文依据: 'supported', 待核实: 'uncertain', 未提及: 'missing' }

export default {
  components: { FileSearch, Sparkles, X },
  props: {
    accountId: { type: [Number, String], required: true },
    filters: { type: Object, required: true },
  },
  emits: ['close', 'edit', 'details', 'session-change'],
  setup(props, { emit }) {
    const dialog = ref(null)
    const batch = ref(null)
    const activeId = ref(null)
    const loading = ref(false)
    const message = ref('')
    const suspended = ref(false)
    const action = ref('')
    const modelConsent = ref(false)
    const sourceContent = ref('')
    const sourceLine = ref(null)
    let closed = false
    let focusVersion = 0
    let verification

    const activeJob = computed(() => batch.value?.items.find(item => item.id === activeId.value))
    const appliedFilters = computed(() => Object.entries(props.filters).map(([key, value]) => [filterLabels[key], value]))
    const resumeLines = computed(() => sourceContent.value.split('\n'))

    function clearSource() {
      sourceContent.value = ''
      sourceLine.value = null
    }

    function clearReport() {
      batch.value = null
      activeId.value = null
      modelConsent.value = false
      clearSource()
    }

    async function checkAccount() {
      const { user } = await api('/session')
      if (closed) return false
      if (user?.role === 'CANDIDATE' && String(user.id) === String(props.accountId)) return true
      throw Object.assign(new Error('登录账号已变化'), { status: 401 })
    }

    function showError(error, checking = false) {
      if (closed) return
      clearReport()
      if (error.status === 401 || error.status === 403) {
        emit('session-change')
        return
      }
      if (error.status === 409) {
        message.value = checking
          ? '简历或职位已变化，原报告已清除。请重新计算。'
          : '请先保存在线简历再试。如果简历或职位刚有变更，可以重新计算。'
      } else if (error.status === 503) {
        message.value = '推荐服务暂不可用。你可以稍后重试，或关闭报告继续浏览职位。'
      } else {
        message.value = checking ? '暂时无法核验报告，已清除本次结果。请重新计算。' : '暂时无法生成推荐，请稍后重试。'
      }
    }

    async function load(generate = false) {
      if (closed || loading.value || action.value) return
      if (generate && (!batch.value?.enabled || !modelConsent.value)) return
      clearReport()
      message.value = ''
      loading.value = true
      try {
        if (!await checkAccount()) return
        const result = await api('/ai/recommendations', 'POST', { ...props.filters, generate })
        if (!await checkAccount()) return
        batch.value = result
        activeId.value = result.items[0]?.id ?? null
        if (suspended.value && !document.hidden && document.hasFocus()) await verifyOnFocus()
      } catch (error) {
        showError(error)
      } finally {
        loading.value = false
      }
    }

    function verify(current) {
      const round = focusVersion
      if (verification?.batch === current && verification.round === round) return verification.promise
      const check = async () => {
        try {
          if (!await checkAccount() || batch.value !== current) return null
          if (!current.items.length) return {}
          const items = current.items.map(({ id, stamp }) => ({ id, stamp }))
          const result = await api('/ai/recommendations/verify', 'POST', { version: current.version, items })
          if (!await checkAccount() || batch.value !== current || round !== focusVersion) return null
          if (result.valid !== true || typeof result.content !== 'string') throw new Error('无有效原文')
          return result
        } catch (error) {
          if (batch.value === current && round === focusVersion) showError(error, true)
          return null
        }
      }
      const request = { batch: current, round, promise: check() }
      verification = request
      request.promise.then(() => {
        if (verification === request) verification = null
      })
      return request.promise
    }

    function suspend() {
      focusVersion++
      suspended.value = true
    }

    async function verifyOnFocus() {
      if (closed || document.hidden) return
      const round = focusVersion
      const current = batch.value
      if (current) {
        suspended.value = true
        await verify(current)
      }
      if (!closed && round === focusVersion) suspended.value = false
    }

    function onVisibilityChange() {
      if (document.hidden) suspend()
      else verifyOnFocus()
    }

    function selectJob(job) {
      activeId.value = job.id
      clearSource()
    }

    async function useReport(kind, reference) {
      const current = batch.value
      if (!current || closed || loading.value || suspended.value || action.value) return
      const round = focusVersion
      action.value = kind
      try {
        const verified = await verify(current)
        if (!verified || closed || batch.value !== current || round !== focusVersion || document.hidden) return
        if (kind === 'details') {
          dialog.value.close()
          emit('details', reference.id)
          return
        }
        const line = verified.content.split('\n')[reference.line - 1]
        if (!reference.quote || !line?.includes(reference.quote)) {
          showError({ status: 409 }, true)
          return
        }
        sourceContent.value = verified.content
        sourceLine.value = reference.line
        await nextTick()
        if (closed || batch.value !== current || round !== focusVersion) return
        const target = dialog.value?.querySelector('.c-recommend-resume [aria-current="true"]')
        target?.focus({ preventScroll: true })
        target?.scrollIntoView({ block: 'center' })
      } finally {
        action.value = ''
      }
    }

    function close() {
      closed = true
      clearReport()
      dialog.value.close()
      emit('close')
    }

    onMounted(() => {
      dialog.value.showModal()
      window.addEventListener('focus', verifyOnFocus)
      window.addEventListener('blur', suspend)
      window.addEventListener('pageshow', verifyOnFocus)
      window.addEventListener('pagehide', suspend)
      document.addEventListener('visibilitychange', onVisibilityChange)
      load()
    })
    onBeforeUnmount(() => {
      closed = true
      window.removeEventListener('focus', verifyOnFocus)
      window.removeEventListener('blur', suspend)
      window.removeEventListener('pageshow', verifyOnFocus)
      window.removeEventListener('pagehide', suspend)
      document.removeEventListener('visibilitychange', onVisibilityChange)
    })

    return {
      dialog, batch, activeJob, appliedFilters, searchSources, evidenceStates, loading, message, suspended,
      action, modelConsent, sourceLine, resumeLines, clearSource, selectJob, useReport, load, close,
    }
  },
  template: `
    <dialog ref="dialog" class="c-recommend-dialog" aria-labelledby="c-recommend-title"
      data-testid="resume-recommendations" @cancel.prevent="close" @keydown.esc.stop.prevent="close">
      <header class="c-recommend-header">
        <div class="c-recommend-title">
          <span><file-search :size="22" aria-hidden="true" /></span>
          <h2 id="c-recommend-title">按简历找职位</h2>
        </div>
        <button type="button" class="c-recommend-close" aria-label="关闭推荐报告" autofocus @click="close">
          <x :size="21" aria-hidden="true" />
        </button>
      </header>
      <div class="c-recommend-body">
        <div class="c-recommend-intro">
          <div class="c-recommend-filters" data-testid="recommendation-filters">
            <strong>推荐范围</strong>
            <span v-for="[label, value] in appliedFilters" :key="label">{{ label }} · {{ value }}</span>
            <span v-if="!appliedFilters.length">不限</span>
          </div>
          <small>仅采用上方筛选条件，最多推荐 3 个在招职位。搜索词、薪资和公司筛选不参与推荐。</small>
        </div>
        <p v-if="loading || suspended" class="c-recommend-status" role="status">{{ loading ? '正在匹配职位并核对简历证据…' : '正在核验简历版本和职位状态…' }}</p>
        <p v-else-if="message" class="c-recommend-status" role="status">{{ message }}</p>
        <template v-else-if="batch">
          <p class="c-recommend-origin">
            简历版本 {{ batch.version }} · {{ searchSources[batch.semantic] || '本次按简历内容匹配' }}
          </p>
          <div v-if="activeJob" class="c-recommend-grid">
            <div class="c-recommend-jobs" role="group" aria-label="候选职位">
              <button v-for="job in batch.items" :key="job.id" type="button" data-testid="recommendation-job"
                :aria-pressed="job.id === activeJob.id" :disabled="!!action" @click="selectJob(job)">
                <strong>{{ job.title }}</strong>
                <span>{{ job.company }} · {{ job.city }}{{ job.district ? ' · ' + job.district : '' }}</span>
                <b>{{ job.salary }}</b>
                <small v-if="job.rows.some(row => row.state === '有原文依据')" class="c-recommend-match">{{ job.rows.filter(row => row.state === '有原文依据').length }} 项有原文依据</small>
                <small v-else class="c-recommend-related">仅语义相关</small>
              </button>
            </div>
            <article class="c-recommend-report" data-testid="recommendation-report" :aria-busy="!!action">
              <div class="c-recommend-report-header">
                <div>
                  <h3>{{ activeJob.title }} · 证据报告</h3>
                  <small>{{ activeJob.source || (activeJob.remote ? '含模型建议' : '离线规则分析') }}</small>
                </div>
                <button type="button" class="c-btn c-outline" :disabled="!!action" data-testid="recommendation-details"
                  @click="useReport('details', activeJob)">查看职位详情</button>
              </div>
              <p v-if="activeJob.requirements" class="c-recommend-requirements">{{ activeJob.requirements }}</p>
              <p class="c-recommend-note" v-if="activeJob.rows.some(row => row.state === '有原文依据')">以下仅核对简历中写明的技能。未提及的技能可以补充经历后重新核对。</p>
              <p class="c-recommend-note" v-else>经历与岗位描述相近，但没有找到对应技能的原文依据。请先核实岗位要求。</p>
              <ul v-if="activeJob.groups.length" class="c-recommend-groups" aria-label="组合要求">
                <li v-for="group in activeJob.groups" :key="group.operator + group.labels.join('|')">
                  <strong>{{ group.operator === 'ANY' ? '任选一项' : '全部要求' }}</strong>
                  <span>{{ group.labels.join(group.operator === 'ANY' ? ' 或 ' : ' 且 ') }}</span>
                  <span class="c-recommend-state" :data-state="evidenceStates[group.state]">{{ group.state }}</span>
                </li>
              </ul>
              <ul v-if="activeJob.rows.length" class="c-recommend-rows" aria-label="逐项核对">
                <li v-for="row in activeJob.rows" :key="row.label">
                  <div class="c-recommend-row-header">
                    <strong>{{ row.label }}</strong>
                    <span class="c-recommend-state" :data-state="evidenceStates[row.state]">{{ row.state }}</span>
                  </div>
                  <p v-if="row.explanation">{{ row.explanation }}</p>
                  <button v-for="citation in row.citations" :key="citation.line" class="c-recommend-citation"
                    data-testid="recommendation-citation" type="button" :disabled="!!action" @click="useReport('citation', citation)">
                    <span>简历第 {{ citation.line }} 行</span><q>{{ citation.quote }}</q>
                  </button>
                  <p v-if="row.question" class="c-recommend-question"><strong>待确认</strong> {{ row.question }}</p>
                </li>
              </ul>
              <p v-else class="c-recommend-note">该职位暂无可逐项核对的要求。</p>
            </article>
          </div>
          <p v-else class="c-recommend-status" role="status">当前筛选下暂无推荐职位。可以返回职位列表放宽筛选，或更新简历后重算。</p>
          <section v-if="sourceLine !== null" class="c-recommend-resume" aria-label="已保存在线简历">
            <div class="c-recommend-report-header">
              <h3>已保存在线简历 · 版本 {{ batch.version }}</h3>
              <button type="button" class="c-link" @click="clearSource">收起原文</button>
            </div>
            <ol aria-label="简历原文行号">
              <li v-for="(line, index) in resumeLines" :key="index" :aria-current="sourceLine === index + 1 ? 'true' : null"
                data-testid="recommendation-resume-line" :data-line="index + 1" tabindex="-1">{{ line }}</li>
            </ol>
          </section>
          <section v-if="batch.enabled && batch.items.length" class="c-recommend-model" aria-label="可选模型建议">
            <h3><sparkles :size="16" aria-hidden="true" /> 可选模型建议</h3>
            <p>本次会将筛选后的技能词、任务词及证据行号发送到 DeepSeek，用于选择追问方向，可能产生费用。请仅使用虚构数据。</p>
            <label><input v-model="modelConsent" type="checkbox" :disabled="!!action"> 我确认使用虚构数据并知晓可能收费</label>
            <button type="button" class="c-btn c-outline" data-testid="recommendation-generate"
              :disabled="!modelConsent || !!action" @click="load(true)">生成模型建议</button>
          </section>
        </template>
      </div>
      <footer class="c-recommend-footer">
        <button type="button" class="c-btn c-outline" data-testid="recommendation-edit"
          :disabled="loading || !!action || suspended" @click="$emit('edit')">编辑在线简历</button>
        <button type="button" class="c-btn c-primary" data-testid="recommendation-retry"
          :disabled="loading || !!action || suspended" @click="load()">离线重算</button>
      </footer>
    </dialog>
  `,
}
