import { computed, nextTick, onMounted, onUnmounted, reactive, ref, watch } from 'vue'
import {
  ArrowLeft, ArrowRight, Bell, BriefcaseBusiness, Building2, Calendar, CalendarCheck2,
  ChartNoAxesColumnIncreasing, ChevronDown, ChevronLeft, ChevronRight, CircleHelp,
  ClipboardCheck, Download, Eye, FileCheck2, FileText, Funnel, House, MapPin,
  MessageSquareMore, Plus, Search, Send, Settings, ShieldAlert, UserRound, UsersRound, Video, X,
} from 'lucide-vue-next'
import { api } from '../api.js'
import shell from './shell.html?raw'
import recruiter from './recruiter.html?raw'
import admin from './admin.html?raw'
import './staff.css'

const recruiterMenu = [
  ['dashboard', '工作台', 'House'], ['jobs', '职位管理', 'BriefcaseBusiness'],
  ['candidates', '候选人', 'UserRound'], ['messages', '消息沟通', 'MessageSquareMore'],
  ['calendar', '面试日程', 'CalendarCheck2'], ['approvals', '用人审批', 'FileCheck2'],
]
const adminMenu = [
  ['dashboard', '数据概览', 'ChartNoAxesColumnIncreasing'], ['users', '用户管理', 'UserRound'],
  ['companies', '企业管理', 'Building2'], ['review', '职位审核', 'ClipboardCheck'],
  ['fairs', '招聘会管理', 'Calendar'], ['reports', '投诉与举报', 'ShieldAlert'],
  ['organization', '组织与权限', 'UsersRound'], ['system', '系统管理', 'Settings'],
]
const statusText = {
  ACTIVE: '正常', DISABLED: '已停用', PENDING: '待审核', DECLINED: '已驳回', APPROVED: '已批准',
  OPEN: '招聘中', CLOSED: '已关闭', SUBMITTED: '待筛选', VIEWED: '已查看',
  INTERVIEW: '面试中', OFFER: '已录用', REJECTED: '不合适', DRAFT: '草稿',
  SCHEDULED: '已安排', CANCELLED: '已取消', RESOLVED: '已处理',
}
const roleText = { CANDIDATE: '求职者', RECRUITER: '招聘者', ADMIN: '管理员' }
const fairText = { OPEN: '报名中', LIVE: '进行中', CLOSED: '已结束', DRAFT: '草稿' }
const fairTone = { OPEN: 'blue', LIVE: 'green', CLOSED: 'gray', DRAFT: 'gray' }
const fairPageSize = 5
const fairCovers = ['/art/office.webp', '/art/lounge.webp', '/art/room.webp']
const fairTransitions = { DRAFT: ['OPEN'], OPEN: ['LIVE', 'CLOSED'], LIVE: ['CLOSED'], CLOSED: [] }
const fairTransitionText = {
  OPEN: { title: '发布招聘会', confirm: '确认发布', description: '发布后，求职者可在校园招聘页查看活动并报名。', success: '招聘会已发布。' },
  LIVE: { title: '开始活动', confirm: '确认开始', description: '开始后，活动将显示为进行中，并停止接受新报名。', success: '招聘会已开始。' },
  CLOSED: { title: '结束活动', confirm: '确认结束', description: '结束后，活动将从校园招聘页下架。管理端仍可查看报名名单。', success: '招聘会已结束。' },
}
const permissions = {
  users: '用户管理', companies: '企业管理', jobs: '职位审核', fairs: '招聘会管理',
  reports: '投诉与举报', organization: '组织与权限', system: '系统管理',
}
const stages = ['SUBMITTED', 'VIEWED', 'INTERVIEW', 'OFFER', 'REJECTED']
const defaultTab = { approvals: 'PENDING', review: 'PENDING', companies: 'PENDING', reports: 'PENDING', system: 'logs' }
const resumeParts = value => String(value || '').split(/\r?\n/).reduce((parts, line) => {
  const heading = line.match(/^(求职意向|个人优势|工作经历|工作经验|教育经历|教育背景|项目经历|项目经验|技能|联系方式)[：:]\s*(.*)$/)
  if (heading) parts.push({ title: heading[1], content: heading[2] })
  else if (parts.length) parts.at(-1).content += '\n' + line
  else if (line.trim()) parts.push({ title: '', content: line })
  return parts
}, [])
const jobFields = [
  ['title', '职位名称'], ['approval_id', '用人申请'], ['salary', '薪资范围'],
  ['city', '工作城市'], ['district', '城区'], ['address', '工作地点'],
  ['experience', '工作经验'], ['education', '学历要求'], ['category', '职位分类'],
  ['channel', '招聘类型'], ['skills', '技能标签'],
]
const emptyJob = () => ({
  title: '', approval_id: '', salary: '', city: '', district: '', address: '',
  experience: '', education: '', category: '', channel: '社会招聘', skills: '', description: '', requirements: '',
})
const formatDate = value => String(value || '').replace('T', ' ').slice(0, 16)
const localDate = value => {
  const date = new Date(value)
  return [date.getFullYear(), String(date.getMonth() + 1).padStart(2, '0'), String(date.getDate()).padStart(2, '0')].join('-')
}
const shiftDay = (date, days) => {
  const next = new Date(date)
  next.setDate(next.getDate() + days)
  return next
}
const monday = date => shiftDay(date, -((date.getDay() + 6) % 7))
const hits = (query, ...fields) => fields.some(value => String(value ?? '').toLowerCase().includes(query.trim().toLowerCase()))
const healthy = status => ['APPROVED','OPEN','ACTIVE','OFFER','RESOLVED'].includes(status)
const tone = status => healthy(status) ? 'green' : ['DECLINED','DISABLED','REJECTED','CANCELLED'].includes(status) ? 'red' : ['CLOSED','DRAFT'].includes(status) ? 'gray' : 'blue'
const fileExport = (filename, headings, rows) => {
  const cell = value => {
    const text = String(value ?? '')
    const safe = /^[=+\-@\t\r]/.test(text) ? "'" + text : text
    return '"' + safe.replaceAll('"', '""') + '"'
  }
  const file = new Blob(['\ufeff', [headings, ...rows].map(row => row.map(cell).join(',')).join('\r\n')], { type: 'text/csv;charset=utf-8' })
  const href = URL.createObjectURL(file)
  const link = document.createElement('a')
  link.href = href
  link.download = filename + '.csv'
  link.click()
  setTimeout(() => URL.revokeObjectURL(href), 2000)
}

export default {
  components: {
    ArrowLeft, ArrowRight, Bell, BriefcaseBusiness, Building2, Calendar, CalendarCheck2,
    ChartNoAxesColumnIncreasing, ChevronDown, ChevronLeft, ChevronRight, CircleHelp,
    ClipboardCheck, Download, Eye, FileCheck2, FileText, Funnel, House, MapPin,
    MessageSquareMore, Plus, Search, Send, Settings, ShieldAlert, UserRound, UsersRound, Video, X,
  },
  props: { user: { type: Object, required: true } },
  emits: ['logout'],
  template: shell.replace('<!-- RECRUITER -->', recruiter).replace('<!-- ADMIN -->', admin),
  setup(props, { emit }) {
    const adminMode = computed(() => props.user.role === 'ADMIN')
    const prefix = computed(() => adminMode.value ? 'admin' : 'recruiter')
    const menu = computed(() => adminMode.value ? adminMenu : recruiterMenu)
    const route = reactive({ page: 'dashboard', id: 0, candidate: 0, approval: 0 })
    let lastHash
    const filters = reactive({ q: '', tab: '', stage: '', job: '', role: '', department: '', start: '', end: '', action: '', period: 7 })
    const notifications = ref(false)
    const accountMenu = ref(false)
    const data = ref({})
    const jobs = ref([])
    const applications = ref([])
    let loadRevision = 0
    const failure = ref('')
    const jobsDenied = ref(false)
    const busy = ref(false)
    const loading = ref(true)
    const toast = ref('')
    const toastBad = ref(false)
    let hideToast
    const dialog = ref('')
    const modal = ref({})
    const modalError = ref('')
    const settingsForm = ref({})
    const reviewNote = ref('')
    const privateNote = ref('')
    const compose = ref('')
    const chatHistory = ref(null)
    const form = reactive(emptyJob())
    const tablePage = ref(1)
    const week = ref(monday(new Date()))
    const profileTab = ref('resume')
    const jobTimer = ref(30)
    const contact = computed(() => data.value.companies?.find(company => company.id === props.user.companyId))
    const userAvatar = computed(() => props.user.role === 'RECRUITER' ? '/art/hr.webp' : '')
    const validPages = computed(() => menu.value.map(item => item[0]).concat(adminMode.value ? [] : ['publish']))
    const readRoute = () => {
      if (lastHash === location.hash) return
      lastHash = location.hash
      const [path, query] = lastHash.split('?')
      const [, scope, page, key] = path.split('/')
      const params = new URLSearchParams(query)
      const nextPage = scope === prefix.value && validPages.value.includes(page) ? page : 'dashboard'
      if (nextPage !== route.page) clear()
      route.page = nextPage
      route.id = Number(key) || 0
      route.candidate = Number(params.get('candidate')) || 0
      route.approval = Number(params.get('approval')) || 0
      filters.tab = params.has('tab') ? params.get('tab') : defaultTab[nextPage] || ''
      filters.job = params.get('job') || ''
      filters.start = params.get('from') || ''
      accountMenu.value = false
      notifications.value = false
    }
    const url = (page, id, query) => {
      const path = '#/' + prefix.value + '/' + page + (id ? '/' + id : '')
      return query ? path + '?' + new URLSearchParams(query) : path
    }
    const navigate = (page, id, query) => {
      location.hash = url(page, id, query)
      readRoute()
    }
    const pageTitle = computed(() => ({ publish: route.id ? '编辑职位' : '发布职位', dashboard: adminMode.value ? '数据概览' : '招聘工作台' })[route.page] || menu.value.find(item => item[0] === route.page)?.[1])
    const hasPermission = key => !adminMode.value || !key || !Array.isArray(data.value.permissions) || data.value.permissions.includes(key)
    const menuPermission = key => ({ review: 'jobs' })[key] || (key === 'dashboard' ? '' : key)
    const approvalRows = computed(() => data.value.approvals || [])
    const pendingApproval = computed(() => approvalRows.value.filter(row => row.status === 'PENDING'))
    const approved = computed(() => approvalRows.value.filter(row => row.status === 'APPROVED'))
    const interviews = computed(() => data.value.interviews || [])
    const interviewFor = row => interviews.value.find(item => item.application_id === row.id && item.status === 'SCHEDULED')
    const today = localDate(new Date())
    const todayLabel = new Date().toLocaleDateString('zh-CN', { ...(adminMode.value ? { year: 'numeric' } : {}), month: 'long', day: 'numeric', ...(adminMode.value ? {} : { weekday: 'short' }) })
    const todayInterviews = computed(() => interviews.value.filter(item => String(item.time).startsWith(today) && item.status === 'SCHEDULED').sort((a, b) => String(a.time).localeCompare(String(b.time))))
    const newApplications = computed(() => applications.value.filter(row => row.status === 'SUBMITTED'))
    const recentApplications = computed(() => applications.value.filter(row => String(row.applied_at).slice(0, 10) >= localDate(shiftDay(new Date(), -jobTimer.value + 1))))
    const recruiterMetrics = computed(() => {
      const stats = data.value.recruiterStats
      const day = stats?.day ?? today
      return [
        ['在招职位', stats?.openJobs ?? jobs.value.filter(row => row.status === 'OPEN').length, 'jobs', 'OPEN'],
        ['新收简历', stats?.newApplications ?? applications.value.filter(row => String(row.applied_at).startsWith(day)).length, 'candidates', '', day],
        ['待筛选', stats?.pendingApplications ?? newApplications.value.length, 'candidates', 'SUBMITTED'],
        ['今日面试', stats?.todayInterviews ?? todayInterviews.value.length, 'calendar', ''],
      ]
    })
    const rollup = computed(() => jobs.value.map(job => {
      const rows = recentApplications.value.filter(row => row.job_id === job.id)
      return { ...job, total: rows.length, screened: rows.filter(row => ['VIEWED','INTERVIEW','OFFER'].includes(row.status)).length,
        interview: rows.filter(row => ['INTERVIEW','OFFER'].includes(row.status)).length, offer: rows.filter(row => row.status === 'OFFER').length }
    }))
    const jobRows = computed(() => jobs.value.filter(job =>
      hits(filters.q, job.title, job.city, job.company, job.skills) &&
      (!filters.tab || job.status === filters.tab) && (!filters.job || job.city === filters.job)))
    const candidateRows = computed(() => applications.value.filter(row =>
      hits(filters.q, row.candidate, row.title) && (!filters.tab || row.status === filters.tab) &&
      (!filters.job || row.job_id === Number(filters.job)) && (!filters.start || String(row.applied_at).slice(0,10) >= filters.start)))
    const adminUsers = computed(() => (data.value.users || []).filter(row =>
      hits(filters.q, row.name, row.username, row.department, row.company) &&
      (!filters.role || row.role === filters.role) && (!filters.stage || row.status === filters.stage) &&
      (!filters.department || (filters.department === '-' ? !row.department : row.department === filters.department))))
    const companies = computed(() => (data.value.companies || []).filter(row => hits(filters.q, row.name, row.industry) && (!filters.tab || row.status === filters.tab)))
    const fairs = computed(() => (data.value.fairs || []).filter(row => hits(filters.q, row.title, row.place) && (!filters.tab || row.status === filters.tab)))
    const fairCompanyOptions = computed(() => (data.value.companies || []).filter(row => row.status === 'ACTIVE' || modal.value.company_ids?.includes(row.id)))
    const reports = computed(() => (data.value.reports || []).filter(row => hits(filters.q, row.title, row.content) && (!filters.tab || row.status === filters.tab)))
    const logs = computed(() => (data.value.logs || []).filter(row =>
      hits(filters.q, row.actor, row.action, row.target) &&
      (!filters.action || row.action === filters.action) &&
      (!filters.start || String(row.time).slice(0,10) >= filters.start) &&
      (!filters.end || String(row.time).slice(0,10) <= filters.end)))
    const departments = computed(() => [...new Set((data.value.users || []).map(item => item.department).filter(Boolean))])
    const messages = computed(() => data.value.messages || [])
    const unread = computed(() => messages.value.filter(row => row.sender_id !== props.user.id && !row.read).length)
    const unreadNotices = computed(() => (data.value.notices || []).filter(row => !row.read).length)
    const conversations = computed(() => {
      const groups = new Map()
      for (const row of messages.value) {
        const key = String(row.job_id) + '/' + String(row.candidate_id)
        if (!groups.has(key)) groups.set(key, [])
        groups.get(key).push(row)
      }
      return [...groups.values()].map(rows => {
        const sorted = [...rows].sort((a,b) => a.id - b.id)
        const last = sorted.at(-1)
        return { ...last, rows: sorted, unread: sorted.filter(row => row.sender_id !== props.user.id && !row.read).length }
      }).sort((a,b) => b.id - a.id)
    })
    const conversationRows = computed(() => conversations.value.filter(row =>
      hits(filters.q, row.candidate, row.title, row.content) && (!filters.tab || row.unread)))
    const selectedChat = computed(() => {
      if (!route.id) return conversationRows.value[0]
      const existing = conversations.value.find(row => row.job_id === route.id && row.candidate_id === route.candidate)
      if (existing) return existing
      const candidate = applications.value.find(row => row.job_id === route.id && row.candidate_id === route.candidate)
      return candidate ? { ...candidate, rows: [], unread: 0 } : undefined
    })
    const chatApplicant = computed(() => applications.value.find(row =>
      row.job_id === selectedChat.value?.job_id && row.candidate_id === selectedChat.value?.candidate_id))
    const approvalList = computed(() => approvalRows.value.filter(row => !filters.tab || row.status === filters.tab))
    const selected = computed(() => {
      const list = ({
        approvals: approvalList.value, candidates: candidateRows.value,
        companies: companies.value, review: jobRows.value, reports: reports.value,
      })[route.page] || []
      return list.find(row => row.id === route.id) || list[0]
    })
    const currentNote = computed(() => (data.value.notes || []).find(row => row.application_id === selected.value?.id)?.content || '')
    const pagedRows = (rows, size = 8) => rows.slice((tablePage.value - 1) * size, tablePage.value * size)
    const pageCount = (rows, size = 8) => Math.max(1, Math.ceil(rows.length / size))
    const fairPageCount = computed(() => pageCount(fairs.value, fairPageSize))
    const fairPages = computed(() => {
      const count = Math.min(5, fairPageCount.value)
      const first = Math.max(1, Math.min(tablePage.value - 2, fairPageCount.value - count + 1))
      return Array.from({ length: count }, (_, index) => first + index)
    })
    const trend = computed(() => {
      const counts = Object.fromEntries((data.value.stats?.trend || []).map(row => [String(row.date).slice(0,10), row]))
      return Array.from({ length: Number(filters.period) }, (_, index) => {
        const date = localDate(shiftDay(new Date(), index - Number(filters.period) + 1))
        const row = counts[date] || {}
        return { date, count: Number(row.applications ?? row.count ?? 0), users: Number(row.users || 0), companies: Number(row.companies || 0), jobs: Number(row.jobs || 0) }
      })
    })
    const metrics = computed(() => [
      ['新增注册用户', trend.value.reduce((sum, row) => sum + row.users, 0), 'UsersRound'],
      ['新增认证企业', trend.value.reduce((sum, row) => sum + row.companies, 0), 'Building2'],
      ['新增在招职位', trend.value.reduce((sum, row) => sum + row.jobs, 0), 'BriefcaseBusiness'],
      [Number(filters.period) === 1 ? '今日投递' : '近' + filters.period + '天投递', trend.value.reduce((sum, row) => sum + row.count, 0), 'Send'],
    ])
    const chart = computed(() => {
      const max = Math.max(3, Math.ceil(Math.max(...trend.value.map(row => row.count)) / 3) * 3)
      const points = trend.value.map((row, index) => ({
        ...row,
        x: trend.value.length === 1 ? 375 : 59 + 632 * index / (trend.value.length - 1),
        y: 208 - 166 * row.count / max,
      }))
      const labels = points.filter((_, index) => points.length <= 7 || index % Math.ceil(points.length / 6) === 0 || index === points.length - 1)
      return { points, labels, max, line: points.map(point => point.x + ',' + point.y).join(' ') }
    })
    const pending = computed(() => [
      { label: '企业认证', page: 'companies', unit: '家', icon: 'Building2', rows: (data.value.companies || []).filter(row => row.status === 'PENDING') },
      { label: '职位审核', page: 'review', unit: '条', icon: 'ClipboardCheck', rows: jobs.value.filter(row => row.status === 'PENDING') },
      { label: '投诉举报', page: 'reports', unit: '条', icon: 'ShieldAlert', rows: (data.value.reports || []).filter(row => row.status === 'PENDING') },
    ].filter(item => hasPermission(menuPermission(item.page))))
    const pendingItems = computed(() => pending.value
      .flatMap(group => group.rows.map(row => ({ ...row, group })))
      .sort((a,b) => String(b.created_at || b.updated_at || b.time || '').localeCompare(String(a.created_at || a.updated_at || a.time || ''))))
    const weekDays = computed(() => Array.from({ length: 7 }, (_, index) => shiftDay(week.value, index)))
    const calendarHours = Array.from({ length: 14 }, (_, index) => index + 8)
    const calendarItems = (date, hour) => interviews.value.filter(item =>
      String(item.time).slice(0,10) === localDate(date) && Number(String(item.time).slice(11,13)) === hour &&
      (!filters.job || applications.value.find(row => row.id === item.application_id)?.job_id === Number(filters.job)) &&
      (!filters.stage || item.status === filters.stage))
    const formKey = computed(() => 'zhire.staff.draft.' + props.user.id)
    const jobCount = status => jobs.value.filter(row => row.status === status).length
    const candidateCount = status => applications.value.filter(row => row.status === status).length
    const firstName = name => String(name || '用').slice(0, 1)
    const avatarFor = name => name === '林晓' ? '/art/lin.webp' : ''
    const jobOptions = computed(() => [...new Set(jobs.value.map(row => row.city).filter(Boolean))])
    const logActions = computed(() => [...new Set((data.value.logs || []).map(row => row.action).filter(Boolean))])

    function showToast(message, error = false) {
      toast.value = message
      toastBad.value = error
      clearTimeout(hideToast)
      hideToast = setTimeout(() => { toast.value = '' }, 6000)
    }

    async function load(quiet = false) {
      const revision = ++loadRevision
      if (!quiet) loading.value = true
      try {
        const requests = [api('/workspace')]
        if (adminMode.value) requests.push(api('/admin/jobs'))
        else requests.push(api('/recruiter/jobs'), api('/recruiter/applications'))
        const results = await Promise.allSettled(requests)
        if (revision !== loadRevision) return false
        if (results[0].status === 'rejected') throw results[0].reason
        data.value = results[0].value
        jobsDenied.value = adminMode.value && results[1].status === 'rejected' && results[1].reason.status === 403
        if (results[1].status === 'fulfilled') jobs.value = results[1].value || []
        else if (jobsDenied.value) jobs.value = []
        else throw results[1].reason
        if (results[2]?.status === 'fulfilled') applications.value = results[2].value || []
        else if (results[2]) throw results[2].reason
        failure.value = ''
        return true
      } catch (error) {
        if (revision === loadRevision) failure.value = error.status === 401 ? '登录已失效，请退出后重新进入工作台。' : error.message
        return false
      } finally {
        if (revision === loadRevision) loading.value = false
      }
    }

    async function run(work, message, done) {
      if (busy.value) return
      busy.value = true
      modalError.value = ''
      try {
        await work()
        done?.()
        if (message) showToast(message)
        await load(true)
      } catch (error) {
        modalError.value = error.message
        showToast(error.message, true)
        if (error.status === 409) await load(true)
      } finally {
        busy.value = false
      }
    }

    const action = (type, values, message, close = false) =>
      run(() => api('/actions/' + type, 'POST', values), message, close ? closeDialog : undefined)

    function jump(page, tab = '', from = '') {
      navigate(page, 0, { tab, ...(from ? { from } : {}) })
    }

    function select(id) {
      navigate(route.page, id, { tab: filters.tab, ...(filters.job ? { job: filters.job } : {}), ...(filters.start ? { from: filters.start } : {}) })
    }

    function chooseChat(row) {
      navigate('messages', row.job_id, { candidate: row.candidate_id })
      markConversation(row)
    }

    async function markConversation(row) {
      if (!row.unread) return
      try {
        await api('/actions/read', 'POST', { job_id: row.job_id, candidate_id: row.candidate_id })
        data.value = { ...data.value, messages: messages.value.map(message =>
          message.job_id === row.job_id && message.candidate_id === row.candidate_id && message.sender_id !== props.user.id
            ? { ...message, read: true } : message) }
      } catch (error) {
        showToast(error.message, true)
      }
    }

    function send() {
      const { job_id, candidate_id } = selectedChat.value || {}
      const content = compose.value.trim()
      if (content && job_id && candidate_id) {
        run(() => api('/actions/message', 'POST', { job_id, candidate_id, content }), '', () => { compose.value = '' })
      }
    }

    function clear() {
      Object.assign(filters, { q: '', tab: '', stage: '', job: '', role: '', department: '', start: '', end: '', action: '', period: 7 })
      tablePage.value = 1
    }

    function closeDialog() {
      dialog.value = ''
      modalError.value = ''
    }

    function openDialog(type, row = {}) {
      modalError.value = ''
      dialog.value = type
      modal.value = {
        ...row,
        company_ids: [...(row.company_ids || [])].map(Number),
        permissions: [...(row.permissions ?? (row.role === 'ADMIN' ? Object.keys(permissions) : []))],
        ...(type === 'fair' && { time: row.time ? String(row.time).slice(0, 16) : '' }),
        ...(type === 'interview' ? {
          application_id: row.application_id || row.id || '',
          id: row.application_id ? row.id : undefined,
          time: row.time ? String(row.time).slice(0,16) : '',
          place: row.place || '',
          note: row.note || '',
        } : {}),
      }
    }

    function saveFair() {
      const { id, title, place, time, company_ids } = modal.value
      return action('fair', { id, title, place, time, company_ids, ...(id ? {} : { status: 'DRAFT' }) }, '招聘会已保存。', true)
    }

    function changeFairStatus() {
      const { id, next } = modal.value
      return action('fair', { id, status: next }, fairTransitionText[next].success, true)
    }

    function exportFair(row) {
      fileExport('招聘会报名名单-' + row.id, ['报名人', '账号', '报名时间'],
        (row.attendees || []).map(person => [person.name, person.username, formatDate(person.joined_at)]))
    }

    async function downloadApplication(row) {
      try {
        const response = await fetch('/api/applications/' + row.id + '/file', { headers: { 'X-Zhiping-Request': 'web' } })
        if (!response.ok) {
          const result = await response.json().catch(() => ({}))
          throw new Error(result.message || '附件下载失败，请重试。')
        }
        const href = URL.createObjectURL(await response.blob())
        const link = document.createElement('a')
        link.href = href
        link.download = row.file_name || '投递附件'
        link.click()
        setTimeout(() => URL.revokeObjectURL(href), 2000)
      } catch (error) {
        showToast(error.message, true)
      }
    }

    function reportMetricSeries(page, stage) {
      const records = page === 'jobs' ? jobs.value.filter(row => row.status === stage)
        : page === 'calendar' ? interviews.value.filter(row => row.status === 'SCHEDULED')
          : applications.value.filter(row => !stage || row.status === stage)
      const values = Array.from({ length: 7 }, (_, index) => {
        const date = localDate(shiftDay(new Date(), index - 6))
        return records.filter(row => String(row.created_at || row.applied_at || row.time || row.updated_at).startsWith(date)).length
      })
      const max = Math.max(1, ...values)
      const points = values.map((value, index) => [5 + index * 20, 45 - value / max * 31])
      const line = points.map(point => point.join(',')).join(' ')
      return { points, line, fill: 'M5 49 L' + line + ' L125 49Z' }
    }

    function refreshForm() {
      if (route.page !== 'publish') return
      const saved = route.id ? jobs.value.find(row => row.id === route.id) : undefined
      let draft = {}
      if (!route.id && !route.approval) {
        try { draft = JSON.parse(localStorage.getItem(formKey.value) || '{}') } catch { draft = {} }
      }
      const approval = approved.value.find(row => row.id === route.approval)
      Object.assign(form, emptyJob(), saved || draft, approval ? { title: approval.title, approval_id: approval.id } : {})
    }

    function saveDraft() {
      try {
        localStorage.setItem(formKey.value, JSON.stringify(Object.fromEntries(Object.keys(emptyJob()).map(key => [key, form[key]]))))
        showToast('草稿已保存到当前浏览器。')
      } catch (error) {
        showToast('草稿保存失败，请检查浏览器存储权限。', true)
      }
    }

    function approvalChange() {
      const approval = approved.value.find(row => row.id === Number(form.approval_id))
      if (approval && !form.title.trim()) form.title = approval.title
    }

    function publish() {
      const draft = Object.fromEntries(Object.keys(emptyJob()).map(field => [field, form[field]]))
      if (!route.id && !draft.approval_id) return showToast('请选择一项已批准的用人申请。', true)
      draft.approval_id = draft.approval_id ? Number(draft.approval_id) : null
      const editing = route.id
      run(
        () => editing ? api('/actions/editJob', 'POST', { ...draft, id: editing }) : api('/recruiter/jobs', 'POST', draft),
        '职位已提交平台审核。',
        () => {
          if (!editing) {
            try { localStorage.removeItem(formKey.value) } catch { /* browser storage unavailable */ }
          }
          closeDialog()
          navigate('jobs')
        },
      )
    }

    function changeApplication(status) {
      const id = selected.value?.id
      if (!id) return
      run(() => api('/recruiter/applications/' + id, 'PATCH', { status }), '候选人进度已更新。', closeDialog)
    }

    function setReview(row, status, note) {
      if (!note.trim()) return showToast('请填写审核意见。', true)
      run(() => api('/admin/jobs/' + row.id, 'PATCH', { status, note }), status === 'OPEN' ? '审核通过，职位已公开。' : '职位已驳回。', () => { reviewNote.value = '' })
    }

    function exportDashboard() {
      fileExport('数据概览', ['日期', '新增注册用户', '新增认证企业', '新增在招职位', '投递量'], trend.value.map(row => [row.date, row.users, row.companies, row.jobs, row.count]))
    }

    function exportUsers() {
      fileExport('用户列表', ['姓名','账号','角色','部门','状态'], adminUsers.value.map(row => [row.name,row.username,roleText[row.role],row.department,statusText[row.status]]))
    }

    function exportLogs() {
      fileExport('操作日志', ['操作时间','操作人','操作对象','操作类型','结果'], logs.value.map(row => [formatDate(row.time),row.actor,row.target,row.action,row.result]))
    }

    function pickTab(tab) {
      navigate(route.page, 0, { tab, ...(filters.job ? { job: filters.job } : {}), ...(filters.start ? { from: filters.start } : {}) })
    }

    function toggleNotifications() {
      notifications.value = !notifications.value
      accountMenu.value = false
      if (notifications.value) load(true)
    }

    const openCalendar = item => openDialog('interviewDetail', item)
    const scrollChat = () => nextTick(() => { if (chatHistory.value) chatHistory.value.scrollTop = chatHistory.value.scrollHeight })
    const keydown = event => {
      if (event.key === 'Escape') {
        closeDialog()
        notifications.value = false
        accountMenu.value = false
      }
    }

    watch(() => route.page, (page, previous) => {
      reviewNote.value = ''
      closeDialog()
      profileTab.value = 'resume'
      if (page === 'calendar' && previous) week.value = monday(new Date())
      if (previous && !loading.value) load(true)
      window.scrollTo(0, 0)
    }, { immediate: true, flush: 'sync' })
    watch(() => [route.page, route.id, route.approval, loading.value], refreshForm)
    watch(() => selected.value?.id, () => { reviewNote.value = ''; profileTab.value = 'resume' })
    watch(() => JSON.stringify(data.value.settings || {}), value => { settingsForm.value = JSON.parse(value) }, { immediate: true })
    watch([() => selected.value?.id, currentNote], ([, value]) => { privateNote.value = value }, { immediate: true })
    watch(() => [filters.q, filters.tab, filters.stage, filters.job, filters.role, filters.department, filters.start, filters.end, filters.action], () => { tablePage.value = 1 })
    watch(fairPageCount, count => {
      if (route.page === 'fairs') tablePage.value = Math.min(tablePage.value, count)
    })
    watch([() => selectedChat.value?.job_id, () => selectedChat.value?.candidate_id], () => {
      compose.value = ''
      scrollChat()
    })
    watch(() => selectedChat.value?.rows.length, scrollChat)
    const poll = setInterval(() => {
      if (!busy.value && !loading.value && document.visibilityState === 'visible' && ['messages','calendar','dashboard'].includes(route.page)) load(true)
    }, 15000)
    onMounted(async () => {
      readRoute()
      addEventListener('hashchange', readRoute)
      addEventListener('keydown', keydown)
      await load()
    })
    onUnmounted(() => {
      loadRevision++
      removeEventListener('hashchange', readRoute)
      removeEventListener('keydown', keydown)
      clearTimeout(hideToast)
      clearInterval(poll)
    })

    return {
      adminMode, menu, menuPermission, route, filters, jobs, applications, data, failure, busy, loading, toast, toastBad, jobsDenied,
      notifications, accountMenu, dialog, modal, modalError, reviewNote, privateNote, compose, chatHistory, form, tablePage,
      week, profileTab, jobTimer, contact, userAvatar, pageTitle, approvalRows, pendingApproval, approved, today, todayLabel, settingsForm,
      todayInterviews, newApplications, recruiterMetrics, rollup, jobRows, candidateRows, adminUsers, companies, fairs, reports, logs, departments,
      unread, unreadNotices, conversations, conversationRows, selectedChat, chatApplicant, approvalList, selected, metrics, chart, pending, pendingItems,
      weekDays, calendarHours, jobOptions, logActions, statusText, roleText, fairText, permissions, stages, jobFields, formatDate, localDate,
      fairTone, fairPageSize, fairPageCount, fairPages, fairCovers, fairTransitions, fairTransitionText, fairCompanyOptions, saveFair, changeFairStatus, exportFair,
      shiftDay, tone, jobCount, candidateCount, firstName, avatarFor, url, navigate, load, hasPermission, jump, select, chooseChat, send, clear,
      openDialog, closeDialog, saveDraft, approvalChange, publish, changeApplication, setReview, exportDashboard, exportUsers, exportLogs,
      pickTab, toggleNotifications, openCalendar, pagedRows, pageCount, calendarItems, action, showToast, logout: () => emit('logout'),
      exportRegistration: row => fileExport('企业登记表-' + row.id,
        ['企业名称', '行业', '规模', '登记地址', '企业介绍', '登记时间'],
        [[row.name, row.industry, row.size, row.address, row.intro, formatDate(row.created_at)]]),
      downloadApplication, resumeParts, interviewFor, miniSeries: reportMetricSeries,
    }
  },
}
