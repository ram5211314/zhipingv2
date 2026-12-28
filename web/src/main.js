import { computed, createApp, nextTick, onBeforeUnmount, onMounted, reactive, ref, watch } from 'vue'
import { ArrowDownToLine, ArrowLeft, ArrowRight, Bell, BriefcaseBusiness, Building2, CalendarDays, Check, ChevronDown, ChevronRight, Clock3, CodeXml, Ellipsis, ExternalLink, Eye, FileText, Globe2, House, Layers3, LayoutGrid, LockKeyhole, Map as MapIcon, MapPin, Megaphone, MessageCircle, Paintbrush, Paperclip, Plus, Search, Send, Settings, Share2, SlidersHorizontal, Sparkles, Star, TrendingUp, Upload, UserRound, X } from 'lucide-vue-next'
import { api } from './api'
import Staff from './staff/index.js'
import AiPanel from './ai/index.js'
import ResumeRecommendations from './ai/recommendations.js'
import template from './shell.html?raw'
import './style.css'

const icons = {
  download: ArrowDownToLine, back: ArrowLeft, arrow: ArrowRight, bell: Bell, briefcase: BriefcaseBusiness, building: Building2,
  calendar: CalendarDays, check: Check, down: ChevronDown, right: ChevronRight, clock: Clock3, code: CodeXml, more: Ellipsis,
  external: ExternalLink, eye: Eye, file: FileText, globe: Globe2, home: House, layers: Layers3, grid: LayoutGrid,
  lock: LockKeyhole, map: MapIcon, pin: MapPin, megaphone: Megaphone, message: MessageCircle, brush: Paintbrush, paperclip: Paperclip,
  plus: Plus, search: Search, send: Send, settings: Settings, share: Share2, sliders: SlidersHorizontal, sparkles: Sparkles,
  star: Star, trend: TrendingUp, upload: Upload, user: UserRound, close: X,
}
const Ico = {
  props: ['name', 'size'],
  setup: () => ({ icons }),
  template: '<component :is="icons[name]" :size="size || 19" :stroke-width="1.75" aria-hidden="true" />',
}
const Logo = {
  props: ['row'],
  template: '<span class="c-company-mark" :class="row?.mark?.length > 2 ? \'wide\' : \'\'" :data-company="row?.company_id || row?.id || 0">{{ row?.mark || (row?.name || row?.company || \'企\').slice(0, 1) }}</span>',
}
const JobCard = {
  components: { Ico, Logo },
  props: ['row'],
  emits: ['chat', 'open'],
  template: `<article class="c-job-card c-panel">
    <div class="c-row c-job-top"><a :href="'#/job/' + row.id" @click="$emit('open', row)">{{ row.title }}</a><strong class="c-salary">{{ row.salary }}</strong></div>
    <div class="c-meta">{{ [row.city + (row.district ? '·' + row.district : ''), row.experience, row.education].filter(Boolean).join(' ｜ ') }}</div>
    <div class="c-row c-job-foot"><a class="c-company-link" :href="'#/company/' + (row.company_id || 0)"><logo :row="row" /> {{ row.company }}</a>
      <button type="button" class="c-chat-link" @click="$emit('chat', row)"><ico name="message" :size="18" /> 沟通</button></div>
  </article>`,
}

const stages = { SUBMITTED: '已投递', VIEWED: '已查看', INTERVIEW: '面试中', OFFER: '已录用', REJECTED: '不合适' }
const categoryRows = [
  ['code', '技术', ['Java', '前端开发']], ['layers', '产品', ['产品经理', '产品助理']],
  ['brush', '设计', ['UI设计', '视觉设计']], ['megaphone', '运营', ['新媒体', '电商运营']],
  ['trend', '市场', ['市场营销', '品牌策划']], ['grid', '全部职位分类', []],
]
const hotWords = ['Java', '产品经理', 'UI设计师', '数据分析', '运营', '前端开发', '行政专员']
const topNav = [['home', '首页'], ['jobs', '找职位'], ['companies', '看公司'], ['campus', '校园招聘'], ['overseas', '海外招聘']]
const personalLinks = [
  ['messages', 'message', '沟通过'], ['applications', 'send', '我的投递'], ['interviews', 'calendar', '面试安排'],
  ['favorites', 'star', '我的收藏'], ['history', 'clock', '浏览记录'], ['reports', 'bell', '举报记录'], ['profile', 'settings', '账号设置'],
]
const demoAccounts = [['candidate', '求职者 · 林晓'], ['qinghe.hr', '青禾科技 · HR'], ['xinghe.hr', '星河互联 · HR'], ['admin', '平台管理员']]
const resumeSections = [
  ['intent', '求职期望', ['求职意向', '求职期望']], ['summary', '个人优势', ['个人优势', '技能']],
  ['work', '工作经历', ['工作经历', '工作经验']], ['education', '教育经历', ['教育经历', '教育背景']],
  ['project', '项目经历', ['项目经历', '项目经验']],
]
const initialWorkspace = () => ({ companies: [], fairs: [], favorites: [], follows: [], history: [], files: [], messages: [], interviews: [], notices: [], reports: [], profile: {}, platform: {} })
const privatePages = new Set(['messages', 'chat', 'resume', 'applications', 'interviews', 'favorites', 'history', 'profile', 'reports'])
const blankFilters = () => ({ q: '', city: '', experience: '', education: '', district: '', category: '', channel: '', salaryMin: '', industry: '', size: '' })
const jobSearchFilterKeys = ['city', 'district', 'experience', 'education', 'category', 'channel']
const sameId = (first, second) => Number(first) === Number(second)
const date = value => value ? String(value).replace('T', ' ').slice(0, 16) : ''
const dateOnly = value => date(value).slice(5, 10).replace('-', '月') + (value ? '日' : '')
const routeFromHash = () => {
  const [name = 'home', id] = location.hash.replace(/^#\/?/, '').split('/')
  return { name: name || 'home', id: Number(id) || null }
}

createApp({
  components: { Staff, AiPanel, ResumeRecommendations, Ico, Logo, JobCard },
  template,
  setup() {
    const route = ref(routeFromHash())
    const user = ref(null)
    const initialized = ref(false)
    const workspace = ref(initialWorkspace())
    const jobs = ref([])
    const catalogStatus = ref('loading')
    const submittedQuery = ref('')
    const searchMode = ref('hybrid')
    const searchJobs = ref([])
    const searchStatus = ref('idle')
    const semanticSource = ref('')
    const semanticIds = ref(new Set())
    const jobSearchInput = ref(null)
    const splitList = ref(null)
    const directJob = ref(null)
    const applications = ref([])
    const selectedId = ref(null)
    const city = ref(localStorage.getItem('zhiping-city') || '杭州')
    const filters = reactive({ ...blankFilters(), city: city.value })
    const mapDistrict = ref('')
    const mapPlace = ref(false)
    const intentActive = ref('')
    const intentEdit = ref('')
    const jobSort = ref('recommend')
    const feed = ref('recommend')
    const banner = ref(0)
    const companyQuery = ref('')
    const industry = ref('')
    const companySize = ref('')
    const companyCount = ref('')
    const companyRegion = ref('')
    const companyTab = ref('all')
    const companyPageTab = ref('intro')
    const messageQuery = ref('')
    const messageTab = ref('all')
    const messageSelected = ref(null)
    const messageText = ref('')
    const sharedResume = ref(null)
    const appStage = ref('')
    const appPeriod = ref('30')
    const expanded = ref([])
    const resumeTab = ref('online')
    const resume = ref({ content: '', version: null })
    const resumeEdit = ref('')
    const aiDraft = ref('')
    const uploadInput = ref(null)
    const conversationEl = ref(null)
    const dialog = ref(null)
    const aiMode = ref('')
    const aiJob = ref(null)
    const recommendationScope = ref(null)
    const recommendationEditScope = ref(null)
    const currentApplication = ref(null)
    const editingSection = ref(null)
    const previewText = ref('')
    const previewObject = ref('')
    const printing = ref(false)
    const applyJob = ref(null)
    const applyFile = ref('')
    const applyVersion = ref(null)
    const applyBody = ref('')
    const applicationReceipt = ref(null)
    const profileEdit = ref({})
    const reportBody = ref('')
    const login = ref({ username: '', password: '' })
    const pending = ref(null)
    const busy = ref(false)
    const notice = ref('')
    const error = ref(false)
    const loadError = ref('')
    const menuOpen = ref(false)
    const scrollPositions = new Map()
    let previousHash = location.hash
    let routeRun = 0
    let workspaceRun = 0
    let searchRun = 0
    let lastSearchRequest = ''
    let catalogRequest
    let splitScrollTop = 0
    let toastTimer
    let interval
    let dialogTrigger
    let didApplyDefaultCity = false

    const page = computed(() => route.value.name)
    const staff = computed(() => user.value && user.value.role !== 'CANDIDATE')
    const currentJob = computed(() => {
      if (page.value === 'job') return sameId(directJob.value?.id, route.value.id) ? directJob.value : null
      const id = page.value === 'chat' ? route.value.id : selectedId.value
      return jobs.value.find(row => sameId(row.id, id))
    })
    const filterJobRows = computed(() => submittedQuery.value && searchStatus.value === 'ready'
      ? [...jobs.value, ...searchJobs.value]
      : jobs.value)
    const cities = computed(() => [...new Set(['杭州', '上海', '北京', '深圳', city.value, ...filterJobRows.value.map(j => j.city).filter(Boolean)])])
    const filterOptions = computed(() => [
      ['city', '城市', cities.value], ['district', '区县', [...new Set(filterJobRows.value.filter(j => !filters.city || j.city === filters.city).map(j => j.district).filter(Boolean))]],
      ['salaryMin', '薪资待遇', ['10K 及以上', '15K 及以上', '20K 及以上', '25K 及以上', '30K 及以上']],
      ['experience', '工作经验', [...new Set(filterJobRows.value.map(j => j.experience).filter(Boolean))]],
      ['education', '学历要求', [...new Set(filterJobRows.value.map(j => j.education).filter(Boolean))]],
      ['industry', '公司行业', [...new Set(companies.value.map(c => c.industry).filter(Boolean))]],
      ['size', '公司规模', [...new Set(companies.value.map(c => c.size).filter(Boolean))]],
      ['channel', '招聘类型', ['社会招聘', '校园招聘', '海外招聘']],
    ])
    const companies = computed(() => workspace.value.companies.length ? workspace.value.companies : [...new Map(jobs.value.map(j => [j.company_id, { id: j.company_id, name: j.company, industry: j.industry, mark: j.mark }])).values()])
    const company = computed(() => companies.value.find(item => sameId(item.id, route.value.id)))
    const companyJobs = computed(() => company.value ? jobsFor(company.value.id) : [])
    const visibleCompanies = computed(() => companies.value.filter(item =>
      (!companyQuery.value.trim() || [item.name, item.industry, item.intro].some(value => value?.includes(companyQuery.value.trim()))) &&
      (!industry.value || item.industry === industry.value) && (!companySize.value || item.size === companySize.value) &&
      (!companyRegion.value || item.address?.includes(companyRegion.value)) &&
      (!companyCount.value || (companyCount.value === 'open' ? jobsFor(item.id).length > 0 : jobsFor(item.id).length === 0)) &&
      (companyTab.value !== 'following' || workspace.value.follows.some(id => sameId(id, item.id)))))
    const recommendations = computed(() => {
      const rows = jobs.value.filter(j => j.city === city.value)
      if (feed.value === 'new') rows.sort((a, b) => String(b.created_at || b.updated_at).localeCompare(String(a.created_at || a.updated_at)) || b.id - a.id)
      if (feed.value === 'near' && filters.district) rows.sort((a, b) => Number(b.district === filters.district) - Number(a.district === filters.district))
      return rows
    })
    const cityJobs = computed(() => jobs.value.filter(j => j.city === city.value))
    const mapDistricts = computed(() => [...new Set(cityJobs.value.map(j => j.district).filter(Boolean))])
    const mapJobs = computed(() => cityJobs.value.filter(j => !mapDistrict.value || j.district === mapDistrict.value))
    const mapAddress = computed(() => mapPlace.value ? ({
      job: currentJob.value?.address || currentJob.value?.city,
      jobs: splitJob.value?.address || splitJob.value?.city,
      company: company.value?.address,
    })[page.value] || '' : '')
    const salaryFloor = row => Number(String(row.salary || '').match(/\d+(\.\d+)?/)?.[0] || 0)
    const searchRequest = computed(() => {
      if (!submittedQuery.value) return ''
      const params = new URLSearchParams({ q: submittedQuery.value, mode: searchMode.value })
      for (const key of jobSearchFilterKeys) if (filters[key]) params.set(key, filters[key])
      return params.toString()
    })
    const jobListStatus = computed(() => submittedQuery.value ? searchStatus.value : catalogStatus.value)
    const filteredJobs = computed(() => {
      if (jobListStatus.value !== 'ready') return []
      const source = submittedQuery.value ? searchJobs.value : jobs.value
      const sizes = new Map(companies.value.map(item => [Number(item.id), item.size]))
      const rows = source.filter(j =>
        jobSearchFilterKeys.every(key => !filters[key] || filters[key] === j[key]) &&
        (!filters.industry || filters.industry === j.industry) &&
        (!filters.salaryMin || salaryFloor(j) >= parseInt(filters.salaryMin, 10)) &&
        (!filters.size || sizes.get(Number(j.company_id)) === filters.size))
      if (jobSort.value === 'latest') rows.sort((a, b) => String(b.created_at || b.updated_at).localeCompare(String(a.created_at || a.updated_at)) || b.id - a.id)
      if (jobSort.value === 'salary') rows.sort((a, b) => salaryFloor(b) - salaryFloor(a))
      return rows
    })
    const searchFeedback = computed(() => {
      if (!submittedQuery.value || searchStatus.value !== 'ready' || searchMode.value !== 'hybrid') return ''
      if (semanticSource.value === 'unavailable') return '语义搜索暂不可用，已显示关键词结果。'
      if (semanticSource.value === 'disabled') return '本次已按关键词匹配。'
      if (filteredJobs.value.some(row => semanticIds.value.has(Number(row.id)))) return '标记「语义补充」的职位与你描述的需求相关。'
      return ''
    })
    const intents = computed(() => [...new Set(['前端开发', '全栈开发', ...(Array.isArray(workspace.value.profile.intents) ? workspace.value.profile.intents : [])])])
    const splitJob = computed(() => filteredJobs.value.find(row => sameId(row.id, selectedId.value)) || filteredJobs.value[0])
    const chats = computed(() => {
      const byJob = new Map()
      for (const row of workspace.value.messages) {
        const id = Number(row.job_id)
        if (!id) continue
        if (!byJob.has(id)) byJob.set(id, { id, messages: [], unread: 0, title: row.title, company: row.company, name: row.company })
        const item = byJob.get(id)
        item.messages.push(row)
        if (!sameId(row.sender_id, user.value?.id)) {
          item.name = row.sender || row.company
          if (!row.read) item.unread++
        }
      }
      for (const item of byJob.values()) item.messages.sort((a, b) => String(a.time).localeCompare(String(b.time)) || a.id - b.id)
      return [...byJob.values()].sort((a, b) => String(b.messages.at(-1)?.time).localeCompare(String(a.messages.at(-1)?.time)))
    })
    const unread = computed(() => chats.value.reduce((sum, item) => sum + item.unread, 0) + workspace.value.notices.filter(n => !n.read).length)
    const visibleChats = computed(() => chats.value.filter(item =>
      (messageTab.value !== 'unread' || item.unread) &&
      (messageTab.value !== 'interview' || workspace.value.interviews.some(i => applications.value.some(a => sameId(a.id, i.application_id) && sameId(a.job_id, item.id)))) &&
      (!messageQuery.value.trim() || [item.name, item.company, item.title].some(value => value?.includes(messageQuery.value.trim())))))
    const activeChat = computed(() => chats.value.find(row => sameId(row.id, messageSelected.value)))
    const chatJob = computed(() => jobs.value.find(row => sameId(row.id, messageSelected.value)))
    const upcoming = computed(() => workspace.value.interviews.filter(row => row.status === 'SCHEDULED').sort((a, b) => String(a.time).localeCompare(String(b.time)))[0])
    const filteredApplications = computed(() => applications.value.filter(row =>
      (!appStage.value || row.status === appStage.value) &&
      (!appPeriod.value || !row.applied_at || new Date(row.applied_at).getTime() >= Date.now() - Number(appPeriod.value) * 86400000)))
    const title = computed(() => ({ job: '职位详情', company: '公司主页', chat: activeChat.value?.name || chatJob.value?.company || '在线沟通', resume: '我的简历', applications: '我的投递', profile: '我的', interviews: '面试安排', favorites: '我的收藏', history: '浏览记录', reports: '举报记录', campus: '校园招聘', overseas: '海外招聘' })[page.value] || '')
    const resumeParts = computed(() => splitResume(resume.value.content))
    const completion = computed(() => Math.round(resumeSections.filter(([key]) => resumeParts.value[key]?.trim()).length / resumeSections.length * 100))
    const related = computed(() => currentJob.value ? jobs.value.filter(j => !sameId(j.id, currentJob.value.id)).sort((a, b) => Number(sameId(b.company_id, currentJob.value.company_id)) - Number(sameId(a.company_id, currentJob.value.company_id))).slice(0, 3) : [])
    const listedJobs = computed(() => jobs.value.filter(row => workspace.value[page.value]?.some(id => sameId(id, row.id))))
    const profileStats = computed(() => [
      ['messages', chats.value.length, '沟通过'], ['applications', applications.value.length, '已投递'], ['interviews', workspace.value.interviews.filter(i => i.status === 'SCHEDULED').length, '待面试'],
    ])

    function jobsFor(id) {
      return jobs.value.filter(j => sameId(j.company_id, id))
    }

    function flash(text, failed = false) {
      notice.value = text
      error.value = failed
      clearTimeout(toastTimer)
      toastTimer = setTimeout(() => { notice.value = '' }, failed ? 7000 : 3600)
    }

    async function run(action) {
      if (busy.value) return
      busy.value = true
      try { return await action() }
      catch (err) {
        if (err.status === 401 && dialog.value !== 'login') {
          user.value = null
          workspace.value = initialWorkspace()
          applications.value = []
          askLogin(() => run(action))
        }
        flash(err.message, true)
      } finally {
        busy.value = false
      }
    }

    function go(name, id) {
      const target = '#/' + (name === 'home' ? '' : name) + (id ? '/' + id : '')
      if (location.hash === target || (!location.hash && name === 'home')) return
      location.hash = target
    }

    function goHome() {
      menuOpen.value = false
      if (page.value === 'home') window.scrollTo(0, 0)
    }

    function back(fallback = 'home') {
      if (history.length > 1 && previousPages.has(location.hash)) history.back()
      else go(fallback)
    }
    const previousPages = new Set()

    function routeChanged() {
      if (splitList.value) splitScrollTop = splitList.value.scrollTop
      if (!previousHash.startsWith('#/recruiter') && !previousHash.startsWith('#/admin')) {
        scrollPositions.set(previousHash || '#/', window.scrollY)
        previousPages.add(location.hash)
      }
      previousHash = location.hash
      if (staff.value) return
      route.value = routeFromHash()
      menuOpen.value = false
      if (dialog.value !== 'login') dialog.value = null
      aiMode.value = ''
      recommendationScope.value = null
      clearRecommendationEdit()
      const target = scrollPositions.get(location.hash || '#/') || 0
      nextTick(() => {
        window.scrollTo(0, target)
        if (splitList.value) splitList.value.scrollTop = splitScrollTop
      })
      if (initialized.value) {
        if (page.value === 'campus') refreshWorkspace().catch(err => flash(err.message, true))
        loadRoute()
      }
    }

    async function refreshWorkspace() {
      const token = ++workspaceRun
      const owner = user.value?.id
      const payload = await api('/workspace')
      if (token !== workspaceRun || owner !== user.value?.id) return
      workspace.value = { ...initialWorkspace(), ...payload }
      const defaultCity = String(payload.platform?.defaultCity || '').trim()
      if (!didApplyDefaultCity && defaultCity && !localStorage.getItem('zhiping-city')) {
        city.value = defaultCity
        filters.city = defaultCity
        didApplyDefaultCity = true
      }
    }

    function loadJobs() {
      if (catalogRequest) return catalogRequest
      if (catalogStatus.value !== 'ready') catalogStatus.value = 'loading'
      catalogRequest = api('/jobs').then(rows => {
        if (!Array.isArray(rows)) throw new Error('无法读取职位列表')
        jobs.value = rows
        catalogStatus.value = 'ready'
      }).catch(err => {
        if (catalogStatus.value !== 'ready') catalogStatus.value = 'error'
        throw err
      }).finally(() => { catalogRequest = null })
      return catalogRequest
    }

    async function loadSearchJobs() {
      const request = searchRequest.value
      if (!request) return
      const token = ++searchRun
      lastSearchRequest = request
      searchStatus.value = 'loading'
      try {
        const result = await api('/jobs/search?' + request)
        if (token !== searchRun) return
        if (!Array.isArray(result?.items)) throw new Error('无法读取搜索结果')
        searchJobs.value = result.items
        semanticSource.value = result.semanticSource || ''
        semanticIds.value = new Set(Array.isArray(result.semanticIds) ? result.semanticIds : [])
        searchStatus.value = 'ready'
      } catch {
        if (token === searchRun) searchStatus.value = 'error'
      }
    }

    function retryJobList() {
      if (submittedQuery.value) return loadSearchJobs()
      return loadJobs().catch(() => {})
    }

    async function refreshPrivate() {
      if (!user.value || staff.value) return
      const payload = await api('/applications')
      applications.value = Array.isArray(payload) ? payload : []
      if (expanded.value.length === 0 && applications.value.length) expanded.value = [applications.value[0].id]
    }

    async function loadResume() {
      resume.value = await api('/resume')
    }

    async function loadRoute() {
      const token = ++routeRun
      loadError.value = ''
      try {
        if (page.value === 'job') {
          const id = route.value.id
          directJob.value = null
          if (!id) throw new Error('请选择要查看的职位')
          const data = await api('/jobs/' + id)
          if (token !== routeRun) return
          directJob.value = data
          if (user.value) actionQuiet('history', { id })
        }
        if (page.value === 'jobs') {
          if (!submittedQuery.value && initialized.value) await loadJobs().catch(() => {})
          return
        }
        if (['companies', 'company', 'campus', 'overseas'].includes(page.value)) await loadJobs()
        if (page.value === 'company') companyPageTab.value = 'intro'
        if (privatePages.has(page.value) && !user.value) return
        if (page.value === 'resume') await loadResume()
        if (page.value === 'chat' || (page.value === 'messages' && innerWidth > 760)) {
          const id = route.value.id || visibleChats.value[0]?.id
          if (id) await selectChat(id, false)
        }
        if (['applications', 'interviews', 'profile'].includes(page.value)) {
          await refreshPrivate()
          if (token === routeRun && page.value === 'applications' && route.value.id) {
            await revealApplication(route.value.id)
          }
        }
      } catch (err) {
        if (token === routeRun) loadError.value = err.message
      }
    }

    async function boot() {
      try {
        try { user.value = (await api('/session')).user }
        catch (err) { if (err.status !== 401) throw err }
        if (staff.value) return
        const initial = await Promise.allSettled([loadJobs(), refreshWorkspace(), refreshPrivate()])
        const failed = initial.find(result => result.status === 'rejected')
        if (failed) flash(failed.reason.message, true)
        if (page.value === 'home' && !jobs.value.length && failed) loadError.value = failed.reason.message
        else await loadRoute()
      } catch (err) {
        loadError.value = err.message
        flash(err.message, true)
      } finally { initialized.value = true }
    }

    const sessionChannel = typeof BroadcastChannel === 'function' ? new BroadcastChannel('zhiping-session') : null
    onMounted(() => {
      if (sessionChannel) sessionChannel.onmessage = () => {
        if (recommendationScope.value || recommendationEditScope.value) {
          recommendationSessionChanged()
        } else if (aiMode.value === 'chat') {
          aiMode.value = ''
          window.location.reload()
        }
      }
      window.addEventListener('hashchange', routeChanged)
      window.addEventListener('keydown', onKey)
      window.addEventListener('focus', checkRecommendationEditorOnFocus)
      document.addEventListener('visibilitychange', checkRecommendationEditorOnFocus)
      boot()
      interval = setInterval(() => {
        if (user.value && !staff.value && !busy.value && !document.hidden) {
          refreshWorkspace().catch(() => {})
          if (['home', 'profile', 'applications', 'interviews'].includes(page.value)) refreshPrivate().catch(() => {})
        }
      }, 12000)
    })

    onBeforeUnmount(() => {
      sessionChannel?.close()
      window.removeEventListener('hashchange', routeChanged)
      window.removeEventListener('keydown', onKey)
      window.removeEventListener('focus', checkRecommendationEditorOnFocus)
      document.removeEventListener('visibilitychange', checkRecommendationEditorOnFocus)
      clearTimeout(toastTimer)
      clearInterval(interval)
      if (previewObject.value) URL.revokeObjectURL(previewObject.value)
    })

    function onKey(event) {
      if (event.key === 'Escape') {
        if (aiMode.value) aiMode.value = ''
        else if (dialog.value) closeDialog()
        else menuOpen.value = false
      }
      if (event.key === 'Tab' && dialog.value && !aiMode.value) {
        const focusables = [...document.querySelectorAll('.c-dialog :is(button, a[href], input, select, textarea):not(:disabled)')].filter(node => node.getClientRects().length)
        const first = focusables[0]
        const last = focusables.at(-1)
        if (event.shiftKey && document.activeElement === first) {
          event.preventDefault()
          last?.focus()
        } else if (!event.shiftKey && document.activeElement === last) {
          event.preventDefault()
          first?.focus()
        }
      }
    }

    watch(dialog, async (next, old) => {
      if (previewObject.value && !['file-preview', 'apply-preview'].includes(next)) {
        URL.revokeObjectURL(previewObject.value)
        previewObject.value = ''
      }
      if (next && !old) dialogTrigger = document.activeElement
      await nextTick()
      if (next && dialog.value === next) {
        document.querySelector('.c-dialog-close')?.focus({ preventScroll: true })
      } else if (!next && dialogTrigger?.isConnected) {
        dialogTrigger.focus({ preventScroll: true })
      }
    })

    watch([filteredJobs, page], () => {
      if (page.value === 'jobs' && jobListStatus.value === 'ready' && !filteredJobs.value.some(j => sameId(j.id, selectedId.value))) selectedId.value = filteredJobs.value[0]?.id || null
    })

    watch(() => filters.city, next => {
      if (filters.district && !filterJobRows.value.some(job => (!next || job.city === next) && job.district === filters.district)) filters.district = ''
    })

    watch(() => filters.q.trim(), term => {
      if (!term && submittedQuery.value) clearSearch()
    })

    watch(() => page.value === 'jobs' ? searchRequest.value : '', request => {
      if (request && request !== lastSearchRequest) loadSearchJobs()
    })

    watch(() => activeChat.value?.messages.length, () => {
      nextTick(() => { if (conversationEl.value) conversationEl.value.scrollTop = conversationEl.value.scrollHeight })
    })

    watch([() => user.value?.id, () => user.value?.role], () => {
      recommendationScope.value = null
      if (recommendationEditScope.value) {
        clearRecommendationEdit()
        dialog.value = null
      }
    }, { flush: 'sync' })

    function changeCity(value) {
      city.value = value
      localStorage.setItem('zhiping-city', value)
      filters.city = value
      filters.district = ''
      mapDistrict.value = ''
      dialog.value = null
    }

    function openMap(place = false) {
      mapDistrict.value = ''
      mapPlace.value = place === true
      dialog.value = 'map'
    }

    function search(term, category = '') {
      intentActive.value = ''
      if (term !== undefined) filters.q = term
      if (category) filters.category = category
      submitQuery()
      go('jobs')
    }

    function selectSearchMode(mode) {
      if (!filters.q.trim() || searchMode.value === mode) return
      searchMode.value = mode
      search()
    }

    function clearSearch() {
      filters.q = ''
      intentActive.value = ''
      submitQuery()
    }

    function submitQuery() {
      const term = filters.q.trim()
      if (submittedQuery.value !== term) {
        submittedQuery.value = term
        selectedId.value = null
        splitScrollTop = 0
        scrollPositions.set('#/jobs', 0)
        if (splitList.value) splitList.value.scrollTop = 0
        if (page.value === 'jobs') window.scrollTo(0, 0)
      }
      if (term) {
        loadSearchJobs()
      } else {
        searchRun++
        lastSearchRequest = ''
        searchMode.value = 'hybrid'
        searchJobs.value = []
        semanticSource.value = ''
        semanticIds.value = new Set()
        searchStatus.value = 'idle'
      }
    }

    function selectSplit(row) {
      selectedId.value = row.id
      if (innerWidth <= 760) go('job', row.id)
      else {
        if (user.value) actionQuiet('history', { id: row.id })
      }
    }

    function clearFilters() {
      Object.assign(filters, blankFilters())
      intentActive.value = ''
      jobSort.value = 'recommend'
      submitQuery()
    }

    function selectIntent(term) {
      clearFilters()
      filters.city = city.value
      filters.q = term
      intentActive.value = term
      submitQuery()
    }

    function openIntent() {
      secure(() => {
        intentEdit.value = ''
        dialog.value = 'intention'
      })
    }

    function saveIntent() {
      run(async () => {
        const term = intentEdit.value.trim()
        if (!term) return
        const saved = Array.isArray(workspace.value.profile.intents) ? workspace.value.profile.intents : []
        await api('/actions/profile', 'POST', { ...workspace.value.profile, intents: [...new Set([...saved, term])].slice(-4) })
        await refreshWorkspace()
        selectIntent(term)
        closeDialog()
        flash('求职意向已保存')
      })
    }

    function actionQuiet(type, data) {
      return api('/actions/' + type, 'POST', data).then(refreshWorkspace).catch(() => {})
    }

    const closeDialog = () => {
      if (dialog.value === 'login') {
        login.value.password = ''
        pending.value = null
      }
      if (dialog.value === 'edit-resume') clearRecommendationEdit()
      dialog.value = null
    }

    function askLogin(callback = null) {
      pending.value = callback
      dialog.value = 'login'
      menuOpen.value = false
    }

    function secure(callback) {
      if (!user.value) return askLogin(callback)
      return callback()
    }

    function privateNav(name, id) {
      secure(() => go(name, id))
    }

    function fill(username) {
      if (workspace.value.demoLogin) login.value = { username, password: workspace.value.demoLogin }
    }

    async function submitLogin() {
      const nextAction = await run(async () => {
        user.value = (await api('/session', 'POST', login.value)).user
        sessionChannel?.postMessage('changed')
        const next = pending.value
        closeDialog()
        login.value = { username: '', password: '' }
        if (staff.value) {
          go(user.value.role === 'ADMIN' ? 'admin' : 'recruiter')
          return
        }
        const results = await Promise.allSettled([refreshWorkspace(), refreshPrivate()])
        const failed = results.find(result => result.status === 'rejected')
        if (failed) flash(failed.reason.message, true)
        if (privatePages.has(page.value)) await loadRoute()
        return next
      })
      nextAction?.()
    }

    function logout() {
      run(async () => {
        await api('/session', 'DELETE')
        sessionChannel?.postMessage('changed')
        user.value = null
        workspace.value = initialWorkspace()
        applications.value = []
        resume.value = { content: '', version: null }
        aiDraft.value = ''
        aiMode.value = ''
        resumeEdit.value = ''
        messageText.value = ''
        sharedResume.value = null
        applyBody.value = ''
        messageSelected.value = null
        applicationReceipt.value = null
        expanded.value = []
        closeDialog()
        route.value = { name: 'home', id: null }
        go('home')
        await Promise.all([refreshWorkspace(), loadJobs()])
      })
    }

    function hasFlag(key, id) { return workspace.value[key].some(value => sameId(id, value)) }

    function changeFlag(type, key, id) {
      secure(() => run(async () => {
        await api('/actions/' + type, 'POST', { id })
        await refreshWorkspace()
        flash(type === 'favorite' ? (hasFlag(key, id) ? '已收藏该职位' : '已取消收藏') : (hasFlag(key, id) ? '已关注该公司' : '已取消关注'))
      }))
    }

    function openApply(row) {
      secure(() => {
        if (!row?.id) return
        applyJob.value = row
        dialog.value = 'apply'
        applyFile.value = ''
        applyVersion.value = null
        applyBody.value = ''
        applicationReceipt.value = null
        Promise.all([loadResume(), refreshWorkspace()]).then(() => {
          if (dialog.value !== 'apply' || applyJob.value !== row) return
          applyVersion.value = resume.value.version ?? resume.value.updated_at ?? null
          applyBody.value = resume.value.content || ''
          if (workspace.value.files.length) applyFile.value = String(workspace.value.files[0].id)
        }).catch(err => flash(err.message, true))
      })
    }

    const applyReady = computed(() => Boolean(applyFile.value || applyBody.value.trim()))
    function submitApplication() {
      run(async () => {
        const data = applyFile.value ? { file_id: Number(applyFile.value) } : { content: applyBody.value, ...(applyVersion.value == null ? {} : { version: applyVersion.value }) }
        applicationReceipt.value = await api('/jobs/' + applyJob.value.id + '/applications', 'POST', data)
        appStage.value = ''
        appPeriod.value = '30'
        await Promise.all([refreshPrivate(), refreshWorkspace()])
        if (applicationReceipt.value?.id) expanded.value = [applicationReceipt.value.id]
      })
    }

    function showPreview(content = resume.value.content, type = 'preview') {
      if (previewObject.value) URL.revokeObjectURL(previewObject.value)
      previewObject.value = ''
      previewText.value = content
      dialog.value = type
    }

    function splitResume(content) {
      const fields = { intent: '', summary: '', work: '', education: '', project: '', other: '' }
      let active = 'other'
      for (const line of String(content || '').split('\n')) {
        const match = resumeSections.find(([, , aliases]) => aliases.some(alias => line.startsWith(alias + '：') || line.startsWith(alias + ':')))
        if (match) active = match[0]
        const text = match ? line.slice(line.search(/[：:]/) + 1).trim() : line
        if (text.trim()) fields[active] += (fields[active] ? '\n' : '') + text
      }
      return fields
    }

    function openEdit(key, label) {
      editingSection.value = { key, label }
      resumeEdit.value = key === 'full' ? aiDraft.value || resume.value.content : resumeParts.value[key] || ''
      dialog.value = 'edit-resume'
    }

    function saveResume() {
      const editingAccount = user.value?.id
      run(async () => {
        if (!editingAccount || !sameId(editingAccount, user.value?.id)) return
        const recommendationEdit = recommendationEditScope.value
        const { key } = editingSection.value
        const sections = { ...resumeParts.value, [key]: resumeEdit.value.trim() }
        const content = key === 'full' ? resumeEdit.value.trim() : [
          ...resumeSections.filter(([section]) => sections[section]).map(([section, label]) => label + '：' + sections[section]),
          sections.other,
        ].filter(Boolean).join('\n')
        if (!content) return flash('请先填写简历内容', true)
        if (recommendationEdit && !await verifyRecommendationEditor(recommendationEdit)) return
        const saved = await api('/resume', 'PUT', { content, expectedAccountId: editingAccount,
          ...(resume.value.version == null ? {} : { version: resume.value.version }) })
        if (recommendationEdit) {
          if (!await verifyRecommendationEditor(recommendationEdit)) return
          resume.value = saved
          recommendationScope.value = recommendationEdit.filters
        } else {
          await loadResume()
        }
        if (key === 'full') aiDraft.value = ''
        closeDialog()
        flash('简历已保存')
      })
    }

    async function uploadFile(event) {
      const file = event.target.files?.[0]
      event.target.value = ''
      if (!file) return
      run(async () => {
        const body = new FormData()
        body.append('file', file)
        const response = await fetch('/api/files', { method: 'POST', headers: { 'X-Zhiping-Request': 'web' }, body })
        if (!response.ok) {
          const info = await response.json().catch(() => ({}))
          throw new Error(info.message || '上传失败，请重试')
        }
        await refreshWorkspace()
        resumeTab.value = 'files'
        flash('附件已上传')
      })
    }

    async function downloadFile(file, preview = false) {
      await run(async () => {
        const response = await fetch('/api/files/' + file.id, { headers: { 'X-Zhiping-Request': 'web' } })
        if (!response.ok) throw new Error('无法下载附件，请重新登录后再试')
        const blob = await response.blob()
        if (preview && /\.(txt|md)$/i.test(file.name)) {
          const content = await blob.text()
          showPreview(content, dialog.value === 'apply' ? 'apply-preview' : 'file-preview')
          return
        }
        const url = URL.createObjectURL(blob)
        if (preview && /\.pdf$/i.test(file.name)) {
          const type = dialog.value === 'apply' ? 'apply-preview' : 'file-preview'
          showPreview('', type)
          previewObject.value = url
          return
        }
        saveDownload(url, file.name)
        if (preview) flash('附件已下载，可用文档应用查看')
        setTimeout(() => URL.revokeObjectURL(url), 60000)
      })
    }

    function saveDownload(url, name) {
      Object.assign(document.createElement('a'), { href: url, download: name }).click()
    }

    async function exportResume() {
      if (!resume.value.content) return flash('请先填写在线简历', true)
      printing.value = true
      await nextTick()
      const finish = () => { printing.value = false }
      window.addEventListener('afterprint', finish, { once: true })
      window.print()
    }

    async function selectChat(id, changeRoute = true) {
      messageSelected.value = Number(id)
      if (changeRoute && innerWidth <= 760) go('chat', id)
      if (activeChat.value?.unread) await actionQuiet('read', { job_id: Number(id) })
      await nextTick()
      if (conversationEl.value) conversationEl.value.scrollTop = conversationEl.value.scrollHeight
    }

    function chat(row) {
      if (!row?.id) return
      secure(() => {
        messageSelected.value = row.id
        go('chat', row.id)
      })
    }

    function openShareResume() {
      run(async () => {
        await loadResume()
        if (!resume.value.content) return flash('请先保存在线简历', true)
        sharedResume.value = { ...resume.value }
        dialog.value = 'share-resume'
      })
    }

    function sendMessage(shareResume = false) {
      const content = messageText.value.trim()
      if ((!content && !shareResume) || !messageSelected.value) return
      run(async () => {
        if (shareResume && !sharedResume.value?.content) return flash('请先保存在线简历', true)
        await api('/actions/message', 'POST', {
          job_id: messageSelected.value,
          content: shareResume ? '已授权分享在线简历' : content,
          ...(shareResume ? { share_resume: true, version: sharedResume.value.version } : {}),
        })
        messageText.value = ''
        if (shareResume) closeDialog()
        await refreshWorkspace()
      })
    }

    function showNotices() {
      dialog.value = 'notices'
      run(async () => {
        await Promise.all(workspace.value.notices.filter(item => !item.read).map(item => api('/actions/read', 'POST', { id: item.id })))
        await refreshWorkspace()
      })
    }

    function markAll() {
      secure(() => run(async () => {
        await api('/actions/readAll', 'POST', {})
        await refreshWorkspace()
        flash('已标记全部已读')
      }))
    }

    function openAi(mode, row = null) {
      secure(async () => {
        if (mode === 'parse' || mode === 'match') {
          try { await loadResume() }
          catch (err) { return flash(err.message, true) }
        }
        aiJob.value = row
        aiMode.value = mode
      })
    }

    function openRecommendations() {
      secure(() => {
        if (staff.value || !['jobs', 'resume'].includes(page.value)) return
        recommendationScope.value = page.value === 'jobs'
          ? Object.fromEntries(jobSearchFilterKeys.filter(key => filters[key]).map(key => [key, filters[key]]))
          : { city: city.value }
      })
    }

    function clearRecommendationEdit() {
      if (!recommendationEditScope.value) return
      recommendationEditScope.value = null
      resumeEdit.value = ''
    }

    function recommendationSessionChanged() {
      recommendationScope.value = null
      if (recommendationEditScope.value) closeDialog()
      clearRecommendationEdit()
      resume.value = { content: '', version: null }
      window.location.reload()
    }

    async function verifyRecommendationEditor(context) {
      if (recommendationEditScope.value !== context) return false
      try {
        const { user: current } = await api('/session')
        if (recommendationEditScope.value !== context) return false
        if (current?.role === 'CANDIDATE' && sameId(current.id, context.accountId)) return true
        recommendationSessionChanged()
      } catch (err) {
        if (recommendationEditScope.value !== context) return false
        if (err.status === 401 || err.status === 403) recommendationSessionChanged()
        else {
          clearRecommendationEdit()
          if (dialog.value === 'edit-resume') closeDialog()
          flash('暂时无法确认当前账号，请重新打开简历编辑。', true)
        }
      }
      return false
    }

    function checkRecommendationEditorOnFocus() {
      if (recommendationEditScope.value && !document.hidden) verifyRecommendationEditor(recommendationEditScope.value)
    }

    async function editFromRecommendations() {
      if (!recommendationScope.value || !user.value) return
      recommendationEditScope.value = { filters: recommendationScope.value, accountId: user.value.id }
      const context = recommendationEditScope.value
      recommendationScope.value = null
      try {
        const saved = await api('/resume')
        if (!await verifyRecommendationEditor(context)) return
        resume.value = saved
        editingSection.value = { key: 'full', label: '编辑在线简历' }
        resumeEdit.value = saved.content || ''
        dialog.value = 'edit-resume'
      } catch (err) {
        if (recommendationEditScope.value !== context) return
        if (err.status === 401 || err.status === 403) recommendationSessionChanged()
        else {
          clearRecommendationEdit()
          flash(err.message, true)
        }
      }
    }

    function openRecommendedJob(id) {
      recommendationScope.value = null
      go('job', id)
    }

    function openAiCitation(citation) {
      if (citation.kind === 'job') go('job', citation.id)
      else if (citation.kind === 'application') go('applications', citation.id)
    }

    function draftSaved(saved) {
      aiMode.value = ''
      aiDraft.value = ''
      resume.value = saved
      flash('已保存为简历版本 ' + saved.version)
    }

    function acceptDraft(text) {
      aiMode.value = ''
      aiDraft.value = text
      openEdit('full', '核对解析草稿')
    }

    function openProfile(kind = 'profile') {
      secure(() => {
        profileEdit.value = { name: user.value.name, phone: '', city: city.value, status: '在职，考虑机会', ...workspace.value.profile }
        dialog.value = kind
      })
    }

    function saveProfile() {
      run(async () => {
        await api('/actions/profile', 'POST', profileEdit.value)
        await refreshWorkspace()
        dialog.value = dialog.value === 'contact' ? 'apply' : null
        flash('资料已保存')
      })
    }

    function openReport(row) {
      secure(() => {
        applyJob.value = row
        reportBody.value = ''
        dialog.value = 'report'
      })
    }

    function submitReport() {
      run(async () => {
        await api('/actions/report', 'POST', { job_id: applyJob.value.id, title: applyJob.value.title, content: reportBody.value })
        await refreshWorkspace()
        closeDialog()
        flash('举报已提交，可在个人中心查看')
      })
    }

    function shareUrl() {
      run(async () => {
        await navigator.clipboard.writeText(location.href)
        flash('链接已复制')
      })
    }

    function joinFair(fair) {
      secure(() => run(async () => {
        const current = workspace.value.fairs.find(row => sameId(row.id, fair.id))
        if (current?.joined) return
        if (current?.status !== 'OPEN') throw new Error('该招聘会已停止报名')
        try {
          await api('/actions/join', 'POST', { id: fair.id })
        } catch (err) {
          if (err.status === 409) await refreshWorkspace().catch(() => {})
          throw err
        }
        await refreshWorkspace()
        flash('报名成功')
      }))
    }

    function toggleExpand(id) {
      expanded.value = expanded.value.includes(id) ? expanded.value.filter(value => value !== id) : [...expanded.value, id]
    }

    async function revealApplication(id) {
      const row = applications.value.find(item => sameId(item.id, id))
      if (!row) {
        flash('这条投递记录已无法查看。', true)
        return
      }
      if (appStage.value && row.status !== appStage.value) appStage.value = ''
      if (!filteredApplications.value.includes(row)) appPeriod.value = ''
      if (!expanded.value.includes(row.id)) expanded.value = [...expanded.value, row.id]
      await nextTick()
      if (page.value !== 'applications' || !sameId(route.value.id, id)) return
      const toggle = document.getElementById('application-' + id)?.querySelector('.c-application-toggle')
      toggle?.focus({ preventScroll: true })
      toggle?.scrollIntoView({ block: 'center' })
    }

    function interviewFor(id) {
      return workspace.value.interviews.find(row => sameId(row.application_id, id) && row.status === 'SCHEDULED') ||
        workspace.value.interviews.find(row => sameId(row.application_id, id))
    }

    function openInterview(row) {
      currentApplication.value = row
      dialog.value = 'interview'
    }

    function practice(row) {
      const item = jobs.value.find(j => sameId(j.id, row.job_id)) || { title: row.title, company: row.company, id: row.job_id }
      openAi('interview', { ...item, ...row, id: item.id, application_id: row.id })
    }

    function listText(value) {
      return String(value || '').split(/\n+/).map(line => line.replace(/^\s*\d+[.、]\s*/, '').trim()).filter(Boolean)
    }

    function fileSize(size) {
      return size >= 1048576 ? (size / 1048576).toFixed(1) + ' MB' : Math.max(1, Math.round(size / 1024)) + ' KB'
    }

    return {
      route, page, title, user, initialized, staff, workspace, applications, jobs, currentJob, cities, city, filters, filterOptions, feed, banner, mapDistrict, mapDistricts, mapJobs, mapAddress, intents, intentActive, intentEdit, jobSort,
      searchMode, searchFeedback, semanticIds, jobSearchInput, selectSearchMode, clearSearch,
      recommendations, filteredJobs, splitJob, splitList, jobListStatus, retryJobList, companies, company, companyJobs, visibleCompanies, companyQuery, industry, companySize, companyCount, companyRegion, companyTab, companyPageTab,
      visibleChats, activeChat, chatJob, messageQuery, messageTab, messageSelected, messageText, unread, upcoming, appStage, appPeriod, expanded,
      resume, resumeTab, resumeParts, completion, resumeEdit, aiDraft, uploadInput, conversationEl, dialog, aiMode, aiJob, currentApplication, editingSection,
      recommendationScope, openRecommendations, editFromRecommendations, openRecommendedJob, recommendationSessionChanged,
      previewText, previewObject, printing, sharedResume, applyJob, applyFile, applyReady, applicationReceipt, profileEdit, reportBody, login, busy, notice, error, loadError, menuOpen,
      categoryRows, hotWords, topNav, personalLinks, demoAccounts, stages, resumeSections, related, listedJobs, profileStats, filteredApplications, privatePages,
      date, dateOnly, sameId, jobsFor, go, goHome, back, boot, changeCity, openMap, search, selectSplit, clearFilters, selectIntent, openIntent, saveIntent, askLogin, privateNav, fill, submitLogin, closeDialog, logout,
      hasFlag, changeFlag, openApply, submitApplication, showPreview, openEdit, saveResume, uploadFile, downloadFile, exportResume, chat, selectChat, openShareResume, sendMessage,
      showNotices, markAll, openAi, openAiCitation, acceptDraft, draftSaved, openProfile, saveProfile, openReport, submitReport, shareUrl, joinFair, toggleExpand, interviewFor, openInterview, practice, listText, fileSize,
    }
  },
}).mount('#app')
