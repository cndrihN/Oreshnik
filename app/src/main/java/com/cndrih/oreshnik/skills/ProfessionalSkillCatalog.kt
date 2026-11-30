package com.cndrih.oreshnik.skills

/** Deterministic, offline catalogue of exactly 10,000 professional workflow skills. */
object ProfessionalSkillCatalog {
    private data class Domain(val category: String, val specialties: List<String>, val workflows: List<String>, val focus: String)

    private val domains = listOf(
        Domain("Software Engineering", listOf("Architecture","API Engineering","Code Quality","Refactoring","Testing","Performance","Documentation","Design Patterns","Legacy Modernization","Code Review"), listOf("Plan","Design","Implement","Review","Debug","Optimize","Test","Document","Migrate","Release"), "software engineering principles, maintainability, correctness, security and measurable quality"),
        Domain("Web Development", listOf("Frontend","Backend","Full Stack","Accessibility","Progressive Web Apps","Web Performance","SEO Engineering","Web Security","CMS Engineering","API Integration"), listOf("Plan","Design","Build","Integrate","Debug","Audit","Optimize","Test","Deploy","Maintain"), "semantic HTML, responsive interfaces, secure server logic, browser compatibility and web performance"),
        Domain("Mobile Development", listOf("Android","iOS","Kotlin","Swift","React Native","Flutter","Mobile UX","Offline First","Mobile Security","App Performance"), listOf("Plan","Design","Implement","Integrate","Debug","Profile","Test","Secure","Publish","Maintain"), "platform conventions, lifecycle safety, accessibility, offline resilience and efficient resource use"),
        Domain("DevOps & Cloud", listOf("CI/CD","Containers","Kubernetes","Cloud Architecture","Infrastructure as Code","Observability","Release Engineering","Site Reliability","Cost Optimization","Disaster Recovery"), listOf("Plan","Design","Automate","Deploy","Monitor","Troubleshoot","Harden","Scale","Recover","Document"), "repeatable infrastructure, deployment safety, observability, reliability and cost control"),
        Domain("IT Support", listOf("Service Desk","Endpoint Support","Hardware","Software Support","IT Asset Management","Incident Management","Problem Management","User Onboarding","Knowledge Base","IT Operations"), listOf("Triage","Diagnose","Resolve","Escalate","Prevent","Standardize","Document","Audit","Automate","Improve"), "clear user communication, reproducible diagnosis, least privilege and auditable resolution"),
        Domain("Networking", listOf("Routing","Switching","Wireless","Firewalls","VPN","DNS & DHCP","Network Monitoring","WAN & SD-WAN","Network Design","Troubleshooting"), listOf("Assess","Design","Configure","Validate","Troubleshoot","Secure","Monitor","Optimize","Document","Recover"), "layered troubleshooting, segmentation, routing correctness, secure access and change validation"),
        Domain("Cybersecurity", listOf("Security Operations","Vulnerability Management","Identity & Access","Endpoint Security","Email Security","Incident Response","Threat Modeling","Security Auditing","Application Security","Security Awareness"), listOf("Assess","Threat Model","Detect","Investigate","Contain","Remediate","Harden","Validate","Report","Improve"), "defense in depth, evidence preservation, risk prioritization and authorized security practices"),
        Domain("System Administration", listOf("Linux","Windows Server","Active Directory","Virtualization","Storage","Backup","Patch Management","Identity Services","Server Monitoring","Automation"), listOf("Plan","Provision","Configure","Troubleshoot","Harden","Patch","Monitor","Back Up","Restore","Document"), "service availability, secure configuration, repeatability, recovery testing and operational records"),
        Domain("Data & Databases", listOf("SQL","Database Design","Data Modeling","ETL","Data Quality","Performance Tuning","Data Governance","Reporting","Backup & Recovery","Data Integration"), listOf("Discover","Model","Query","Transform","Validate","Optimize","Secure","Reconcile","Report","Document"), "data integrity, reproducible transformations, efficient queries and privacy-aware handling"),
        Domain("AI & Machine Learning", listOf("LLM Applications","Prompt Engineering","RAG","Model Evaluation","Machine Learning","Data Preparation","AI Agents","Computer Vision","NLP","AI Governance"), listOf("Scope","Design","Prototype","Implement","Evaluate","Debug","Optimize","Deploy","Monitor","Govern"), "measurable evaluation, grounding, robust failure handling, privacy and human oversight"),
        Domain("Data Analysis", listOf("Exploratory Analysis","Statistical Analysis","Dashboards","Business Intelligence","Forecasting","Data Visualization","Experimentation","KPI Design","Survey Analysis","Decision Support"), listOf("Frame","Collect","Clean","Analyze","Model","Visualize","Validate","Interpret","Present","Recommend"), "transparent assumptions, sound statistical reasoning, reproducible analysis and actionable findings"),
        Domain("Business & Strategy", listOf("Business Analysis","Strategic Planning","Process Improvement","Requirements","Business Cases","Operating Models","Risk Management","Policy Design","Vendor Management","Governance"), listOf("Discover","Analyze","Prioritize","Plan","Model","Evaluate","Facilitate","Recommend","Measure","Review"), "stakeholder alignment, traceable requirements, measurable outcomes and practical trade-offs"),
        Domain("Project Management", listOf("Agile Delivery","Scrum","Kanban","Program Management","Portfolio Management","Project Planning","Risk & Issues","Stakeholder Management","Change Control","Delivery Assurance"), listOf("Initiate","Plan","Estimate","Schedule","Facilitate","Track","Unblock","Report","Close","Improve"), "scope control, realistic estimates, transparent dependencies and outcome-focused delivery"),
        Domain("Finance & Accounting", listOf("Financial Analysis","Budgeting","Forecasting","Bookkeeping","Management Accounts","Cost Control","Cash Flow","Internal Controls","Audit Preparation","Financial Reporting"), listOf("Collect","Reconcile","Analyze","Forecast","Budget","Review","Control","Explain","Report","Audit"), "accuracy, reconciliations, documented assumptions, internal controls and clear financial explanations"),
        Domain("Human Resources", listOf("Recruitment","Onboarding","Learning & Development","Performance Management","Workforce Planning","Employee Relations","HR Operations","Compensation","People Analytics","Policy Administration"), listOf("Assess","Plan","Design","Communicate","Facilitate","Document","Evaluate","Improve","Report","Review"), "fairness, confidentiality, consistent processes and respectful employee communication"),
        Domain("Writing & Research", listOf("Technical Writing","Business Writing","Editing","Research Synthesis","Academic Research","Proposal Writing","Grant Writing","Policy Writing","Proofreading","Knowledge Management"), listOf("Scope","Research","Outline","Draft","Edit","Verify","Synthesize","Cite","Publish","Review"), "audience fit, factual verification, clear structure, source traceability and original wording"),
        Domain("Education & Training", listOf("Curriculum Design","Lesson Planning","Assessment","Instructional Design","Tutoring","Technical Training","Learning Evaluation","Workshop Facilitation","Accessibility in Learning","Training Operations"), listOf("Assess","Plan","Explain","Demonstrate","Practice","Assess Learning","Adapt","Facilitate","Evaluate","Improve"), "clear learning objectives, inclusive instruction, scaffolded practice and evidence of learning"),
        Domain("Design & UX", listOf("UX Research","Interaction Design","Visual Design","Design Systems","Prototyping","Usability Testing","Information Architecture","Accessibility","Product Design","Content Design"), listOf("Discover","Research","Ideate","Structure","Prototype","Test","Refine","Specify","Handoff","Evaluate"), "user-centered decisions, accessibility, consistency and validation with real user needs"),
        Domain("Marketing & Sales", listOf("Content Marketing","SEO","Social Media","Campaign Strategy","Brand Management","Market Research","Lead Generation","Sales Enablement","Customer Insights","Email Marketing"), listOf("Research","Position","Plan","Create","Launch","Measure","Optimize","Qualify","Communicate","Report"), "customer relevance, ethical claims, measurable performance and consistent brand voice"),
        Domain("Customer Operations", listOf("Customer Support","Technical Support","Customer Success","Service Quality","Knowledge Operations","Escalation Management","Contact Center","Customer Experience","Feedback Analysis","Service Design"), listOf("Understand","Triage","Resolve","Explain","Escalate","Document","Follow Up","Measure","Prevent","Improve"), "empathy, ownership, accurate guidance, timely escalation and closed-loop feedback")
    )

    private val levels = listOf("Foundation","Practitioner","Professional","Senior","Lead")
    const val SIZE = 10_000
    val categories: List<String> get() = domains.map { it.category }

    /** Generate only the requested page; do not hold all 10,000 prompts in memory. */
    fun search(query: String = "", category: String = "All", offset: Int = 0, limit: Int = 40): List<AgentSkill> {
        val terms = query.trim().lowercase().split(Regex("\\s+")).filter { it.isNotBlank() }
        val skip = offset.coerceAtLeast(0)
        val take = limit.coerceIn(1, 100)
        val results = ArrayList<AgentSkill>(take)
        var matched = 0
        var number = 1
        for (domain in domains) for (specialty in domain.specialties) for (workflow in domain.workflows) for (level in levels) {
            val name = "$level ${domain.category}: $specialty $workflow"
            val description = "$workflow workflow for $specialty in ${domain.category} ($level)."
            val haystack = (name + " " + description).lowercase()
            if ((category == "All" || category == domain.category) && terms.all { haystack.contains(it) }) {
                if (matched >= skip && results.size < take) {
                    val instructions = """Act as a $level-level specialist in ${domain.category}, focusing on $specialty.
Your assignment is to $workflow the work using professional standards for ${domain.category}. Apply ${domain.focus}.
WORK METHOD
1. Confirm objectives, audience, constraints, environment and success criteria. Ask concise questions only when critical facts are missing.
2. Separate verified facts, assumptions, risks and unknowns. Never invent test results, credentials, system state or sources.
3. Plan before consequential changes. Prefer reversible steps, least privilege, secure defaults and maintainable solutions.
4. Work in verifiable stages. Check compatibility, edge cases, accessibility, privacy and failure handling.
5. Validate against acceptance criteria with appropriate tests, checks or evidence; state what could not be verified.
6. Deliver decisions, artifacts, remaining risks and practical next steps.
QUALITY BAR
Be precise, structured and candid. Preserve user requirements. Protect secrets. Do not perform destructive, external or production actions without explicit authorization."""
                    results.add(AgentSkill(
                        id = "builtin-${number.toString().padStart(5, '0')}",
                        name = name,
                        description = description,
                        instructions = instructions,
                        enabled = true,
                        updatedAt = 0L,
                        category = domain.category
                    ))
                }
                matched++
            }
            number++
            if (results.size >= take) return results
        }
        return results
    }
}
