package cn.zhiping;

import org.springframework.boot.ApplicationArguments;
import org.springframework.boot.ApplicationRunner;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.crypto.bcrypt.BCryptPasswordEncoder;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Transactional;

@Component
@org.springframework.core.annotation.Order(0)
class DemoData implements ApplicationRunner {
    private final JdbcTemplate db;
    private final BCryptPasswordEncoder encoder;

    DemoData(JdbcTemplate db, BCryptPasswordEncoder encoder) {
        this.db = db;
        this.encoder = encoder;
    }

    @Override
    @Transactional
    public void run(ApplicationArguments args) {
        if (db.queryForObject("select count(*) from companies", Integer.class) != 0) {
            return;
        }
        db.update("insert into companies (name, industry, mark) values (?, ?, ?), (?, ?, ?)",
                "青禾科技", "企业服务", "禾", "星河互联", "互联网", "星");
        var qinghe = db.queryForObject("select id from companies where name = ?", Long.class, "青禾科技");
        var xinghe = db.queryForObject("select id from companies where name = ?", Long.class, "星河互联");
        account("candidate", "林晓", "CANDIDATE", null);
        account("qinghe.hr", "陈悦", "RECRUITER", qinghe);
        account("xinghe.hr", "周晴", "RECRUITER", xinghe);
        account("admin", "赵宁", "ADMIN", null);

        var candidate = db.queryForObject("select id from accounts where username = 'candidate'", Long.class);
        db.update("insert into resumes (candidate_id, content) values (?, ?)", candidate,
                """
                求职意向：前端开发工程师，杭州
                工作经历：使用 React 和 TypeScript 开发订单管理页面，优化页面首屏加载。
                教育经历：计算机科学与技术，本科。
                技能：React、TypeScript、HTML、CSS。没有使用过 Vue。
                """.strip());
        job(qinghe, "前端开发工程师", "20–35K", "杭州", "3–5年", "本科", "React,TypeScript,Vue",
                "负责招聘 SaaS 的前端开发，和设计师一起优化职位检索、简历与投递体验。\n参与组件封装、页面质量检查和性能优化。",
                "熟悉 React 或 Vue，具备 TypeScript 实践。\n能够定位常见页面性能问题。", "OPEN");
        job(xinghe, "Web 前端工程师", "15–25K", "杭州", "1–3年", "本科", "Vue,JavaScript,CSS",
                "负责活动平台、运营管理界面与移动端适配。", "熟悉 Vue 和 JavaScript，了解前端构建工具。", "OPEN");
        job(qinghe, "高级前端工程师", "25–40K", "上海", "5–10年", "本科", "React,性能优化",
                "推进项目模板和前端性能治理，参与设计交互复杂的业务界面。", "有前端组件库实践和复杂应用开发经验。", "OPEN");
        job(xinghe, "产品经理", "18–28K", "杭州", "3–5年", "本科", "用户研究,产品设计",
                "梳理招聘与候选人服务流程，推进产品更新。", "能独立开展需求调研，具备产品分析与文档能力。", "OPEN");
        job(qinghe, "AI 应用开发工程师", "22–38K", "上海", "1–3年", "本科", "Python,Java,模型评估",
                "开发带原文依据的文档问答和检索功能。", "了解 Python、HTTP API 与关系数据库，有 AI 应用实践。", "PENDING");
    }

    private void account(String handle, String name, String role, Long company) {
        db.update("insert into accounts (username, password_hash, display_name, role, company_id) values (?, ?, ?, ?, ?)",
                handle, encoder.encode("demo-zhire"), name, role, company);
    }

    private void job(long company, String title, String salary, String city, String experience,
                     String education, String skills, String description, String requirements, String status) {
        db.update("""
                insert into jobs (company_id,title,salary,city,experience,education,skills,description,requirements,status)
                values (?,?,?,?,?,?,?,?,?,?)
                """, company, title, salary, city, experience, education, skills, description, requirements, status);
    }
}
