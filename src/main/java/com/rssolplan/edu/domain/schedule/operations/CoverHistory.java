package com.rssolplan.edu.domain.schedule.operations;

import lombok.RequiredArgsConstructor;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.stereotype.Repository;

import java.util.HashMap;
import java.util.Map;

/** Counts confirmed lesson occurrences for applicants on the manager's approval list. */
@Repository
@RequiredArgsConstructor
public class CoverHistory {
    private final NamedParameterJdbcTemplate db;

    public record Counts(long currentTerm, Long previousTerm) {}

    public Map<Long, Counts> publicApplicants(long school, long manager) {
        return read("""
                select r.id, r.candidate_id teacher, coalesce(t.academic_year,w.academic_year) yr,
                       coalesce(t.semester,w.semester) sem
                from substitute_responses r join substitute_requests q on q.id=r.substitute_request_id
                left join timetable_set t on t.id=q.dated_term_id and t.school_id=q.school_id
                left join timetable w on w.id=q.timetable_id and w.school_id=q.school_id
                where q.school_id=:school and q.owner_id=:manager and q.status='OPEN'
                  and r.worker_action='ACCEPT' and r.manager_approval='PENDING'
                """, Map.of("school", school, "manager", manager));
    }

    public Map<Long, Counts> directApplicants(long school, long term) {
        return read("""
                select c.id, c.responder teacher, t.academic_year yr, t.semester sem
                from lesson_change c join timetable_set t on t.id=c.term_id
                where t.school_id=:school and t.id=:term and c.kind='SUBSTITUTE' and c.state='ACCEPTED'
                """, Map.of("school", school, "term", term));
    }

    // A dated lesson has one actual teacher. Both approval flows write that same assignment.
    // Swaps move a lesson with its teacher and do not on their own create a cover assignment.
    private static final String DATED_COVERS = """
            select t.academic_year yr, t.semester sem,
                   cast(json_unquote(json_extract(d.actual,'$.teacherId')) as unsigned) teacher,
                   cast(json_unquote(json_extract(d.planned,'$.teacherId')) as unsigned) planned_teacher
            """ + DatedLessons.EFFECTIVE_ROWS + """
             and t.school_id=:school and d.rev>0
             and (t.academic_year,t.semester) in (select yr,sem from wanted)
             and json_unquote(json_extract(d.actual,'$.teacherId')) <> json_unquote(json_extract(d.planned,'$.teacherId'))
             and coalesce(json_unquote(json_extract(d.actual,'$.cancelled')),'false') not in ('true','1')
            """;

    // Before publication, legacy changes refer to a weekly timetable row and a date.
    // Apply the same last-change ordering as LegacyApprovalGuard, excluding dated bindings.
    private static final String LEGACY_CHANGES = """
            select w.academic_year yr, w.semester sem, w.id slot_id, q.substitute_date day_key,
                   r.candidate_id teacher, r.updated_at applied, r.id change_id, 1 kind
            from substitute_requests q join substitute_responses r on r.substitute_request_id=q.id
            join legacy_slots w on w.id=q.timetable_id
            where q.school_id=:school and q.status='FILLED' and r.manager_approval='APPROVED'
              and r.worker_action='ACCEPT' and q.dated_lesson_id is null
              and not exists (select 1 from legacy_approval_input i where i.kind='COVER'
                              and i.request_id=q.id and i.side_no=0 and i.dated_id is not null)
            union all
            select w.academic_year, w.semester, w.id, s.requester_date, s.receiver_id, s.updated_at, s.id, 2
            from timetable_swap_requests s join legacy_slots w on w.id=s.requester_timetable_id
            where s.school_id=:school and s.manager_approval_status='APPROVED'
            union all
            select w.academic_year, w.semester, w.id, s.receiver_date, s.requester_id, s.updated_at, s.id, 2
            from timetable_swap_requests s join legacy_slots w on w.id=s.receiver_timetable_id
            where s.school_id=:school and s.manager_approval_status='APPROVED'
            """;

    private Map<Long, Counts> read(String applicants, Map<String, Long> params) {
        String sql = "with applicants as (" + applicants + """
                ), identities as (
                    select m.id, coalesce(l.teacher_school_user_id,m.id) teacher, coalesce(m.hire_date,date(m.created_at)) since
                    from school_user m left join school_teacher_roster r on r.school_user_id=m.id and r.school_id=m.school_id
                    left join roster_teaching_link l on l.roster_id=r.id
                    where m.school_id=:school
                ), targets as (
                    select a.id, i.teacher, a.yr, a.sem,
                           case a.sem when 1 then a.yr-1 else a.yr end prev_yr,
                           case a.sem when 1 then 2 else 1 end prev_sem
                    from applicants a join identities i on i.id=a.teacher
                ), wanted as (
                    select yr,sem from targets union select prev_yr,prev_sem from targets
                ), legacy_slots as (
                    select w.id,w.academic_year,w.semester,w.teacher_id from timetable w
                    join wanted on wanted.yr=w.academic_year and wanted.sem=w.semester
                    where w.school_id=:school
                ), legacy_changes as (
                """ + LEGACY_CHANGES + """
                ), ranked as (
                    select e.*,row_number() over(partition by slot_id,day_key order by applied desc,change_id desc,kind desc) rn
                    from legacy_changes e
                ), covers as (
                """ + DATED_COVERS + """
                    union all select e.yr,e.sem,e.teacher,w.teacher_id from ranked e
                    join legacy_slots w on w.id=e.slot_id where e.rn=1 and e.kind=1
                ), totals as (
                    select c.yr,c.sem,i.teacher,count(*) n from covers c join identities i on i.id=c.teacher
                    left join identities planned on planned.id=c.planned_teacher
                    where i.teacher<>coalesce(planned.teacher,c.planned_teacher)
                    group by c.yr,c.sem,i.teacher
                )
                select a.id,coalesce(cur.n,0) current_n,
                    case when prev.n is not null then prev.n
                         when exists (select 1 from identities i where i.teacher=a.teacher and i.since<=p.end_date)
                           or exists (select 1 from roster_term rt join school_teacher_roster r on r.id=rt.roster_id
                                      left join roster_teaching_link l on l.roster_id=r.id
                                      where rt.term_id=p.id and coalesce(l.teacher_school_user_id,r.school_user_id)=a.teacher)
                           or exists (select 1 from weekly_lesson w join schedule_version v on v.id=w.version_id
                                      join identities i on i.id=w.teacher_id where v.term_id=p.id and i.teacher=a.teacher)
                           or exists (select 1 from lesson_change c join identities i on i.id=c.responder
                                      where c.term_id=p.id and c.state in ('ACCEPTED','APPROVED','REJECTED') and i.teacher=a.teacher)
                           or exists (select 1 from substitute_responses r join substitute_requests q on q.id=r.substitute_request_id
                                      join identities i on i.id=r.candidate_id left join legacy_slots w on w.id=q.timetable_id
                                      where q.school_id=:school and r.worker_action in ('ACCEPT','REJECT') and i.teacher=a.teacher
                                        and (q.dated_term_id=p.id or (w.academic_year,w.semester)=(a.prev_yr,a.prev_sem)))
                           or exists (select 1 from legacy_slots w join identities i on i.id=w.teacher_id
                                      where w.academic_year=a.prev_yr and w.semester=a.prev_sem and i.teacher=a.teacher)
                         then 0 end previous_n
                from targets a
                left join timetable_set p on p.school_id=:school and p.academic_year=a.prev_yr and p.semester=a.prev_sem
                left join totals cur on cur.teacher=a.teacher and cur.yr=a.yr and cur.sem=a.sem
                left join totals prev on prev.teacher=a.teacher and prev.yr=a.prev_yr and prev.sem=a.prev_sem
                """;
        return db.query(sql, params, rs -> {
            Map<Long, Counts> counts = new HashMap<>();
            while (rs.next()) counts.put(rs.getLong("id"),
                    new Counts(rs.getLong("current_n"), rs.getObject("previous_n", Long.class)));
            return counts;
        });
    }
}
