import { computed, createApp, onMounted, ref } from 'vue'
import { api } from './api'
import template from './shell.html?raw'
import './style.css'

const applicantStages = { SUBMITTED: '已投递', VIEWED: '已查看', INTERVIEW: '面试中', OFFER: '已录用', REJECTED: '不合适' }
const jobStages = { OPEN: '招聘中', PENDING: '待审核', DECLINED: '已驳回' }
const roles = { CANDIDATE: '应聘端', RECRUITER: '招聘端', ADMIN: '平台管理端' }
const demoAccounts = [
  ['candidate', '求职者 · 林晓'], ['qinghe.hr', '青禾科技 · HR'],
  ['xinghe.hr', '星河互联 · HR'], ['admin', '平台管理员'],
]
const jobFields = [
  ['title', '职位名称'], ['salary', '薪资'], ['city', '工作城市'], ['experience', '经验'],
  ['education', '学历'], ['skills', '技能标签（用逗号分隔）'], ['description', '职位描述'], ['requirements', '任职要求'],
]

createApp({
  template,
  setup() {
    const user = ref(null)
    const view = ref('jobs')
    const rows = ref([])
    const jobId = ref(null)
    const mobileDetail = ref(false)
    const filters = ref({ q: '', city: '', experience: '' })
    const busy = ref(false)
    const message = ref('')
    const failed = ref(false)
    const loginOpen = ref(false)
    const login = ref({ username: '', password: '' })
    const pendingAction = ref('')
    const resume = ref('')
    const resumePreview = ref('')
    const applyOpen = ref(false)
    const reviewNote = ref('')
    const selectedId = ref(null)
    const publishForm = ref(Object.fromEntries(jobFields.map(([key]) => [key, ''])))
    const job = computed(() => rows.value.find(row => row.id === jobId.value))
    const selected = computed(() => rows.value.find(row => row.id === selectedId.value))
    const candidate = computed(() => !user.value || user.value.role === 'CANDIDATE')
    const links = computed(() => {
      if (candidate.value) return [['jobs', '找职位'], ['resume', '我的简历'], ['applications', '我的投递']]
      if (user.value.role === 'RECRUITER') return [['recruiter-jobs', '职位管理'], ['publish', '发布职位'], ['candidates', '候选人']]
      return [['review', '职位审核']]
    })
    const title = computed(() => links.value.find(([page]) => page === view.value)?.[1] || '找职位')
    const stageChoices = computed(() => ({
      SUBMITTED: ['VIEWED', 'REJECTED'],
      VIEWED: ['INTERVIEW', 'REJECTED'],
      INTERVIEW: ['OFFER', 'REJECTED'],
    })[selected.value?.status] || [])

    function notice(text, error = false) {
      message.value = text
      failed.value = error
    }

    async function run(action) {
      if (busy.value) return
      busy.value = true
      notice('')
      try {
        await action()
      } catch (error) {
        notice(error.message, true)
      } finally {
        busy.value = false
      }
    }

    async function fetchJobs() {
      rows.value = await api('/jobs?' + new URLSearchParams(filters.value))
      jobId.value = rows.value[0]?.id ?? null
      mobileDetail.value = false
    }

    async function load(page) {
      view.value = page
      rows.value = []
      if (page === 'jobs') await fetchJobs()
      if (page === 'resume') resume.value = (await api('/resume')).content
      if (page === 'applications') rows.value = await api('/applications')
      if (page === 'recruiter-jobs') rows.value = await api('/recruiter/jobs')
      if (page === 'candidates') rows.value = await api('/recruiter/applications')
      if (page === 'review') rows.value = await api('/admin/jobs')
      selectedId.value = rows.value[0]?.id ?? null
      reviewNote.value = ''
    }

    function navigate(page) {
      if (!user.value && page !== 'jobs') {
        pendingAction.value = page
        loginOpen.value = true
        return
      }
      return run(() => load(page))
    }

    function startPage() {
      return ({ RECRUITER: 'recruiter-jobs', ADMIN: 'review' })[user.value?.role] || 'jobs'
    }

    onMounted(() => run(async () => {
      try {
        user.value = (await api('/session')).user
      } catch (error) {
        if (error.status !== 401) throw error
      }
      await load(startPage())
    }))

    function fill(username) {
      login.value = { username, password: 'demo-zhire' }
    }

    function submitLogin() {
      return run(async () => {
        user.value = (await api('/session', 'POST', login.value)).user
        login.value = { username: '', password: '' }
        loginOpen.value = false
        const next = pendingAction.value
        pendingAction.value = ''
        if (user.value.role === 'CANDIDATE' && next === 'apply' && job.value) {
          await showApplication()
          return
        }
        await load(user.value.role === 'CANDIDATE' && ['resume', 'applications'].includes(next) ? next : startPage())
      })
    }

    function closeLogin() {
      loginOpen.value = false
      pendingAction.value = ''
      login.value.password = ''
      notice('')
    }

    function logout() {
      return run(async () => {
        await api('/session', 'DELETE')
        user.value = null
        resume.value = ''
        resumePreview.value = ''
        applyOpen.value = false
        await load('jobs')
      })
    }

    function pickJob(id) {
      jobId.value = id
      mobileDetail.value = true
    }

    async function showApplication() {
      resumePreview.value = (await api('/resume')).content
      applyOpen.value = true
    }

    function openApply() {
      if (!user.value) {
        pendingAction.value = 'apply'
        loginOpen.value = true
        return
      }
      return run(showApplication)
    }

    function submitApplication() {
      return run(async () => {
        await api('/jobs/' + jobId.value + '/applications', 'POST', {})
        applyOpen.value = false
        await load('applications')
        notice('投递已确认，可以在此查看进度。')
      })
    }

    function saveResume() {
      return run(async () => {
        await api('/resume', 'PUT', { content: resume.value })
        notice('简历已保存。')
      })
    }

    function publish() {
      return run(async () => {
        await api('/recruiter/jobs', 'POST', publishForm.value)
        publishForm.value = Object.fromEntries(jobFields.map(([key]) => [key, '']))
        await load('recruiter-jobs')
        notice('职位已提交平台审核。')
      })
    }

    function process(status) {
      return run(async () => {
        await api('/recruiter/applications/' + selectedId.value, 'PATCH', { status })
        selected.value.status = status
        notice('候选人进度已更新。')
      })
    }

    function review(status) {
      return run(async () => {
        await api('/admin/jobs/' + selectedId.value, 'PATCH', { status, note: reviewNote.value })
        selected.value.status = status
        selected.value.review_note = reviewNote.value
        notice(status === 'OPEN' ? '审核通过，职位已公开。' : '职位已驳回。')
      })
    }

    function date(value) {
      return value ? String(value).replace('T', ' ').slice(0, 16) : ''
    }

    return {
      user, view, title, rows, job, selected, selectedId, mobileDetail, filters, busy, candidate, links, message, failed,
      loginOpen, login, resume, resumePreview, applyOpen, reviewNote, publishForm, roles, demoAccounts, jobFields,
      applicantStages, jobStages, stageChoices,
      navigate, search: () => run(fetchJobs), fill, submitLogin, closeLogin, logout, pickJob,
      openApply, submitApplication, saveResume, publish, process, review, date,
    }
  },
}).mount('#app')
