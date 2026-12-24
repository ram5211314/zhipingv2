package cn.zhiping;

import java.time.LocalDateTime;
import java.util.List;
import org.springframework.boot.ApplicationArguments;
import org.springframework.boot.ApplicationRunner;
import org.springframework.core.annotation.Order;
import org.springframework.security.crypto.bcrypt.BCryptPasswordEncoder;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Transactional;

@Component
@Order(10)
class WorkspaceDemo implements ApplicationRunner {
    private final ApiSupport store;
    private final BCryptPasswordEncoder encoder;

    WorkspaceDemo(ApiSupport store, BCryptPasswordEncoder encoder) {
        this.store = store;
        this.encoder = encoder;
    }

    @Override
    @Transactional
    public void run(ApplicationArguments args) {
        if (!applied("workspace-v2")) {
            seedWorkspace();
        }
        if (applied("workspace-v2") && !applied("workspace-v3")) {
            seedRecruitingQueue();
        }
    }

    private boolean applied(String name) {
        return store.db.queryForObject("select count(*) from demo_migrations where name=?", Integer.class, name) != 0;
    }

    private void seedWorkspace() {
        Long candidate = account("candidate");
        Long qingheHr = account("qinghe.hr");
        Long xingheHr = account("xinghe.hr");
        Long admin = account("admin");
        if (candidate == null || qingheHr == null || xingheHr == null || admin == null) return;
        long qinghe = company("青禾科技", "企业服务", "禾", "杭州余杭区 · 未来科技城", "100–499人",
                "青禾科技专注企业数字化服务，为成长型团队提供招聘协作、人才管理和数据分析工具。办公空间位于杭州未来科技城，团队采用跨职能协作方式。");
        long xinghe = company("星河互联", "互联网", "星", "杭州西湖区 · 西溪创意园", "500–999人",
                "星河互联研发活动运营和企业协作平台，团队涵盖产品、设计、数据和工程，面向多行业提供数字化服务。");
        long yunzhi = company("云智数据", "人工智能", "云", "杭州滨江区 · 智慧产业园", "100–499人",
                "云智数据专注于数据治理、智能检索和企业分析，帮助业务团队从日常数据中获得可复核的洞察。");
        long fangzhou = company("方舟设计", "文化创意", "舟", "上海杨浦区 · 创智天地", "20–99人",
                "方舟设计为数字产品提供交互设计、品牌视觉和设计系统服务。");
        long minglu = company("明路教育", "教育", "明", "杭州拱墅区 · 运河商务区", "100–499人",
                "明路教育为终身学习者开发在线课程与职业成长工具。");
        long yuanfang = company("远方智造", "智能制造", "远", "深圳南山区 · 科技园", "500–999人",
                "远方智造构建面向生产研发的软硬件协作平台，支持分布在不同城市的工程团队。");
        long hailing = company("海岭新程", "跨境电商", "海", "新加坡 · 市中心商务区", "100–499人",
                "海岭新程建设跨境供应链和国际零售工具，为区域团队提供协作平台。");
        long pending = company("梧桐智慧", "企业服务", "梧", "杭州上城区 · 钱江新城", "20–99人",
                "为本地中小企业提供项目协作与技术服务。");
        store.db.update("update companies set status='PENDING' where id=? and not exists (select 1 from accounts where company_id=?)",
                pending, pending);

        existingJob(qinghe, "前端开发工程师", "余杭区", "杭州余杭区 · 未来科技城", "技术");
        existingJob(xinghe, "Web 前端工程师", "西湖区", "杭州西湖区 · 西溪创意园", "技术");
        existingJob(qinghe, "高级前端工程师", "浦东新区", "上海浦东新区 · 张江科学城", "技术");
        existingJob(xinghe, "产品经理", "西湖区", "杭州西湖区 · 西溪创意园", "产品");
        existingJob(qinghe, "AI 应用开发工程师", "浦东新区", "上海浦东新区 · 张江科学城", "技术");

        long demoApplicationJob = job(qinghe, "前端工程师（基础平台）", "18–28K", "杭州", "余杭区",
                "3–5年", "本科", "React,TypeScript,组件库", "技术", "社会招聘", "OPEN",
                "维护多业务共享的前端组件和研发工具，参与体验优化与技术评审。",
                "具备组件库或前端工程化实践，可独立完成需求与验收。");
        job(xinghe, "Java 开发工程师", "20–35K", "杭州", "西湖区", "3–5年", "本科",
                "Java,Spring Boot,MySQL", "技术", "社会招聘", "OPEN",
                "负责业务平台的 API 和任务调度开发，编写接口文档，维护数据完整性。",
                "熟悉 Java 和 Spring Boot，理解数据库事务和索引。");
        job(yunzhi, "数据分析师", "15–25K", "杭州", "滨江区", "1–3年", "本科",
                "SQL,Python,可视化", "数据", "社会招聘", "OPEN",
                "围绕用户旅程定义指标，建立数据分析报表并向产品团队解释结论。",
                "能够独立编写 SQL 和完成分析报告，掌握一种可视化工具。");
        job(fangzhou, "UI 设计师", "16–24K", "上海", "杨浦区", "1–3年", "本科",
                "Figma,设计系统,交互设计", "设计", "社会招聘", "OPEN",
                "设计桌面端与移动端产品，维护视觉规范和可访问性规则。",
                "具备独立设计经验，请准备能说明设计决策的作品案例。");
        job(minglu, "内容运营", "10–18K", "杭州", "拱墅区", "1–3年", "本科",
                "内容策划,数据分析,用户运营", "运营", "社会招聘", "OPEN",
                "策划职业成长课程和社群活动，收集反馈并验证内容安排。",
                "具备编辑或运营经验，能用数据分析内容效果。");
        job(yuanfang, "行政专员", "8–12K", "深圳", "南山区", "1–3年", "大专",
                "行政管理,沟通,办公软件", "职能", "社会招聘", "OPEN",
                "协调办公室资源、入职准备及团队活动。",
                "熟悉常用办公工具，能够跟踪并按期反馈事项。");
        job(qinghe, "Java 后端实习生", "6–9K", "杭州", "余杭区", "应届生", "本科",
                "Java,MySQL,Git", "技术", "校园招聘", "OPEN",
                "和导师配合开发招聘管理工具，完善单元验证和操作文档。",
                "计算机相关专业在读，每周能够实习至少四天。");
        job(yunzhi, "数据产品助理", "10–16K", "杭州", "滨江区", "应届生", "本科",
                "产品分析,SQL,需求整理", "产品", "校园招聘", "OPEN",
                "协助产品经理梳理智能数据服务需求，参与用户访谈和验收。",
                "关注数据产品，接受应届生与具有实习经历的求职者。");
        job(fangzhou, "视觉设计实习生", "5–8K", "上海", "杨浦区", "应届生", "大专",
                "Figma,视觉设计,排版", "设计", "校园招聘", "OPEN",
                "协助产品活动和品牌图形设计，为移动界面整理视觉素材。",
                "有可展示的视觉作品，具备基础排版和色彩能力。");
        job(hailing, "跨境业务运营", "18–30K", "新加坡", "市中心", "3–5年", "本科",
                "跨境电商,数据分析,英语", "运营", "海外招聘", "OPEN",
                "跟进区域业务计划，分析跨境订单与渠道表现并协调多地协作。",
                "能用中英文开展日常业务，有跨境项目经验优先。");
        job(yuanfang, "海外项目协调", "20–32K", "东京", "千代田区", "3–5年", "本科",
                "项目管理,日语,交付", "职能", "海外招聘", "OPEN",
                "协调制造工程项目与当地客户交付，维护关键节点和项目资料。",
                "具有项目协调经验，具备用日语开展业务沟通的能力。");
        job(qinghe, "数据产品经理", "20–32K", "杭州", "余杭区", "3–5年", "本科",
                "数据产品,指标体系,SQL", "产品", "社会招聘", "DECLINED",
                "为企业业务团队设计指标管理与分析功能。",
                "有数据产品经历，能协同多个职能团队推进发布。");
        store.db.update("""
                update jobs set review_note='请补充岗位职责中的数据使用范围。'
                where company_id=? and title='数据产品经理' and status='DECLINED' and review_note=''
                """, qinghe);

        store.db.update("update accounts set department='人才招聘组' where id in (?,?) and department=''", qingheHr, xingheHr);
        store.db.update("update accounts set department='运营管理部' where id=? and department=''", admin);
        var resumes = store.rows("select content,version from resumes where candidate_id=?", candidate);
        if (!resumes.isEmpty()) {
            var resume = resumes.getFirst();
            long version = ((Number) resume.get("version")).longValue();
            store.db.update("""
                    insert into resume_versions (candidate_id,version,content)
                    select ?,?,? where not exists (select 1 from resume_versions where candidate_id=? and version=?)
                    """, candidate, version, resume.get("content"), candidate, version);
        }

        long starJob = findJob(xinghe, "Web 前端工程师");
        seedApplication(candidate, demoApplicationJob, "INTERVIEW", -3);
        seedApplication(candidate, starJob, "VIEWED", -5);
        var demoApp = store.one("select id,status from applications where candidate_id=? and job_id=?",
                candidate, demoApplicationJob);
        if ("INTERVIEW".equals(demoApp.get("status"))
                && store.db.queryForObject("select count(*) from interviews where application_id=?", Long.class, demoApp.get("id")) == 0) {
            store.db.update("""
                    insert into interviews (application_id,starts_at,place,note,status) values (?,?,?,?,'SCHEDULED')
                    """, demoApp.get("id"), LocalDateTime.now().plusHours(3).withMinute(0).withSecond(0).withNano(0),
                    "青禾科技 · 线上视频面试", "请准备一份近期前端项目案例，可提前 5 分钟就绪。");
        }
        seedConversation(demoApplicationJob, candidate, qingheHr, "您好，我想进一步了解组件平台的工作内容。",
                "林晓你好，这个岗位主要负责共用组件与工程工具，欢迎在面试中分享你的项目经验。");
        seedConversation(starJob, candidate, xingheHr, "您好，请问这个岗位有移动端研发工作吗？",
                "你好，有移动端适配工作。我们也会在筛选结束后同步最新进度。");
        store.notice(candidate, "青禾科技的前端工程师（基础平台）面试已安排，请查看面试详情。");
        approval(qinghe, qingheHr, "Java 后端开发工程师", "研发中心", 2, "招聘服务业务增长，需要补充接口研发力量。", "APPROVED");
        approval(qinghe, qingheHr, "前端实习生", "产品技术部", 3, "支援校招季页面体验更新和数据运营。", "PENDING");
        approval(qinghe, qingheHr, "产品运营专员", "运营中心", 1, "补充月度数据分析和活动策划人员。", "PENDING");

        long fair = fair("春季校园招聘会 · 杭州站", "杭州 · 青禾科技园", LocalDateTime.now().plusDays(12), "OPEN",
                List.of(qinghe, xinghe, yunzhi));
        fair("春季实习招聘交流会 · 上海站", "上海 · 创智天地", LocalDateTime.now().plusDays(21), "DRAFT",
                List.of(fangzhou, qinghe));
        fair("线上毕业生专场", "线上会议", LocalDateTime.now().minusDays(14), "CLOSED", List.of(minglu));
        store.db.update("""
                insert into fair_members (fair_id,candidate_id)
                select ?,? where not exists (select 1 from fair_members where fair_id=? and candidate_id=?)
                """, fair, candidate, fair, candidate);
        store.db.update("""
                insert into reports (candidate_id,job_id,title,content,status,result)
                values (?,?,?,?,'PENDING','')
                """, candidate, starJob, "职位地点说明有歧义", "想核实岗位所列的工作园区与详细地点是否一致。");
        store.audit(admin, "初始化演示工作区", "虚构演示数据");
        store.db.update("insert into demo_migrations (name) values ('workspace-v2')");
    }

    private void seedRecruitingQueue() {
        long qinghe = ((Number) store.one("select company_id from accounts where username='qinghe.hr'").get("company_id"))
                .longValue();
        long platformJob = recruitingDemoJob(qinghe, "前端工程师（基础平台）");
        long seniorJob = recruitingDemoJob(qinghe, "高级前端工程师");
        long internJob = recruitingDemoJob(qinghe, "Java 后端实习生");
        long jiaqing = demoCandidate("demo.jiaqing", "方嘉晴", """
                求职意向：前端开发工程师，杭州
                工作经历：使用 React 和 TypeScript 维护企业协作平台，设计表格组件并补充交互测试。
                教育经历：软件工程，本科。
                """);
        long yunhao = demoCandidate("demo.yunhao", "顾云昊", """
                求职意向：高级前端工程师，上海
                工作经历：负责组件库、构建配置与首屏性能监测，使用 React 和 Vite 重构内部应用。
                教育经历：计算机科学与技术，本科。
                """);
        long xiaoman = demoCandidate("demo.xiaoman", "沈小满", """
                求职意向：Java 开发实习，杭州
                项目经历：用 Java、Spring Boot 和 MySQL 搭建课程预约系统，完成事务流程和接口文档。
                教育经历：信息管理与信息系统，本科在读。
                """);
        addDemoApplication(jiaqing, platformJob, "SUBMITTED", -1);
        addDemoApplication(yunhao, seniorJob, "SUBMITTED", -2);
        addDemoApplication(xiaoman, internJob, "SUBMITTED", -1);
        long interviewApplication = addDemoApplication(jiaqing, seniorJob, "INTERVIEW", -2);
        if (interviewApplication != 0) {
            var next = LocalDateTime.now().plusDays(1).withHour(14).withMinute(0).withSecond(0).withNano(0);
            while (next.getDayOfWeek().getValue() > 5) next = next.plusDays(1);
            store.db.update("""
                    insert into interviews (application_id,starts_at,place,note)
                    values (?,?,?,?)
                    """, interviewApplication, next, "青禾科技 · 视频面试",
                    "请准备介绍一项你负责的前端项目和一个性能优化案例。");
        }
        job(qinghe, "前端平台开发工程师", "22–34K", "杭州", "余杭区", "3–5年", "本科",
                "React,TypeScript,Vite", "技术", "社会招聘", "PENDING",
                "维护平台前端和可复用组件，协助业务团队接入并完善开发文档。",
                "具有前端工程化经验，能独立定位页面性能与交互问题。");
        store.db.update("insert into demo_migrations (name) values ('workspace-v3')");
    }

    private long recruitingDemoJob(long company, String title) {
        var ids = store.db.queryForList("""
                select id from jobs where company_id=? and status='OPEN'
                order by case when title=? then 0 else 1 end,id limit 1
                """, Long.class, company, title);
        if (!ids.isEmpty()) return ids.getFirst();
        return job(company, "研发协作演示岗位", "12–20K", "杭州", "余杭区", "1–3年", "本科",
                "Java,TypeScript", "技术", "社会招聘", "OPEN",
                "与同事维护招聘平台的业务功能。", "具备一项可说明实现过程的研发项目经验。");
    }

    private long demoCandidate(String username, String name, String content) {
        Long existing = account(username);
        if (existing != null) return existing;
        long id = store.insert("""
                insert into accounts (username,display_name,password_hash,role) values (?,?,?,'CANDIDATE')
                """, username, name, encoder.encode("demo-zhire"));
        String resume = content.strip();
        store.db.update("insert into resumes (candidate_id,content) values (?,?)", id, resume);
        store.db.update("insert into resume_versions (candidate_id,version,content) values (?,1,?)", id, resume);
        return id;
    }

    private long addDemoApplication(long candidate, long job, String status, int dayOffset) {
        var resumes = store.rows("select version,content from resumes where candidate_id=?", candidate);
        if (resumes.isEmpty() || store.db.queryForObject("""
                select count(*) from applications where candidate_id=? and job_id=?
                """, Long.class, candidate, job) != 0) return 0;
        var resume = resumes.getFirst();
        var submitted = LocalDateTime.now().plusDays(dayOffset).withHour(10).withMinute(0).withSecond(0).withNano(0);
        long id = store.insert("""
                insert into applications(candidate_id,job_id,resume_snapshot,resume_version,status,applied_at,updated_at)
                values (?,?,?,?,?,?,?)
                """, candidate, job, resume.get("content"), resume.get("version"), status, submitted,
                "INTERVIEW".equals(status) ? submitted.plusHours(2) : submitted);
        addDemoEvent(id, "SUBMITTED", "简历已投递", submitted);
        if ("INTERVIEW".equals(status)) {
            addDemoEvent(id, "VIEWED", "招聘方已查看简历", submitted.plusHours(1));
            addDemoEvent(id, "INTERVIEW", "招聘方已安排面试", submitted.plusHours(2));
        }
        return id;
    }

    private void addDemoEvent(long application, String status, String note, LocalDateTime date) {
        store.db.update("""
                insert into application_events(application_id,status,note,changed_at) values (?,?,?,?)
                """, application, status, note, date);
    }

    private Long account(String name) {
        var ids = store.db.queryForList("select id from accounts where username=?", Long.class, name);
        return ids.isEmpty() ? null : ids.getFirst();
    }

    private long company(String name, String industry, String mark, String address, String size, String intro) {
        var ids = store.db.queryForList("select id from companies where name=? order by id", Long.class, name);
        if (ids.isEmpty()) {
            return store.insert("insert into companies (name,industry,mark,address,size,intro) values (?,?,?,?,?,?)",
                    name, industry, mark, address, size, intro);
        }
        long id = ids.getFirst();
        store.db.update("""
                update companies set address=case when address='' then ? else address end,
                  size=case when size='' then ? else size end,intro=case when intro='' then ? else intro end where id=?
                """, address, size, intro, id);
        return id;
    }

    private void existingJob(long company, String title, String district, String address, String category) {
        store.db.update("""
                update jobs set district=?,address=?,category=? where company_id=? and title=? and district='' and address=''
                """, district, address, category, company, title);
    }

    private long findJob(long company, String title) {
        return store.db.queryForList("select id from jobs where company_id=? and title=? order by id", Long.class,
                company, title).getFirst();
    }

    private long job(long company, String title, String salary, String city, String district, String experience,
                     String education, String skills, String category, String channel, String status,
                     String description, String requirements) {
        var ids = store.db.queryForList("select id from jobs where company_id=? and title=? order by id", Long.class,
                company, title);
        if (!ids.isEmpty()) return ids.getFirst();
        return store.insert("""
                insert into jobs(company_id,title,salary,city,district,address,experience,education,skills,category,channel,
                    status,description,requirements) values (?,?,?,?,?,?,?,?,?,?,?,?,?,?)
                """, company, title, salary, city, district, city + district, experience, education, skills, category,
                channel, status, description, requirements);
    }

    private void seedApplication(long candidate, long job, String status, int daysAgo) {
        var existing = store.db.queryForObject("select count(*) from applications where candidate_id=? and job_id=?",
                Integer.class, candidate, job);
        if (existing != 0) return;
        String snapshot = """
                求职意向：前端开发工程师，杭州
                工作经历：使用 React 和 TypeScript 开发订单管理页面。
                教育经历：计算机科学与技术，本科。
                技能：React、TypeScript、HTML、CSS。
                """.strip();
        var date = LocalDateTime.now().plusDays(daysAgo).withHour(10).withMinute(0).withSecond(0).withNano(0);
        long id = store.insert("""
                insert into applications (candidate_id,job_id,resume_snapshot,status,applied_at,updated_at)
                values (?,?,?,?,?,?)
                """, candidate, job, snapshot, status, date, date.plusHours(2));
        store.db.update("insert into application_events (application_id,status,note,changed_at) values (?,'SUBMITTED','简历已投递',?)",
                id, date);
        store.db.update("insert into application_events (application_id,status,note,changed_at) values (?,'VIEWED','招聘方已查看简历',?)",
                id, date.plusHours(1));
        if ("INTERVIEW".equals(status)) {
            store.db.update("""
                    insert into application_events (application_id,status,note,changed_at) values (?,'INTERVIEW','招聘方邀请你面试',?)
                    """, id, date.plusHours(2));
        }
    }

    private void seedConversation(long job, long candidate, long hr, String request, String reply) {
        if (store.db.queryForObject("select count(*) from messages where job_id=? and candidate_id=?",
                Long.class, job, candidate) != 0) return;
        var now = LocalDateTime.now();
        store.db.update("""
                insert into messages (job_id,candidate_id,sender_id,content,sent_at,is_read)
                values (?,?,?,?,?,true),(?,?,?,?,?,false)
                """, job, candidate, candidate, request, now.minusHours(3), job, candidate, hr, reply, now.minusMinutes(40));
    }

    private void approval(long company, long hr, String title, String department, int count, String reason, String status) {
        store.db.update("""
                insert into hiring_approvals (company_id,requester_id,title,department,headcount,reason,status,reviewer_id,note)
                values (?,?,?,?,?,?,?,?,?)
                """, company, hr, title, department, count, reason, status, "APPROVED".equals(status) ? hr : null,
                "APPROVED".equals(status) ? "同意补充编制。" : "");
    }

    private long fair(String title, String place, LocalDateTime starts, String status, List<Long> companies) {
        long id = store.insert("insert into fairs (title,place,event_time,status) values (?,?,?,?)", title, place, starts, status);
        for (long company : companies) {
            store.db.update("insert into fair_companies (fair_id,company_id) values (?,?)", id, company);
        }
        return id;
    }
}
