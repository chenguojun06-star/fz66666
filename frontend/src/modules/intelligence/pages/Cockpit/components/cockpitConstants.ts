/**
 * D-934：驾驶舱图表单次加载上限。
 *
 * 背景：原先各图表写死 pageSize=500（ProductionPieChart 为 1000），
 * 超过上限时前端拿不到后续记录、占比静默失真。后端 PageSizeLimitFilter.MAX_PAGE_SIZE=10000，
 * 统一提到 10000 覆盖实际业务量，同时由各图表用 total > records.length 显式提示截断，
 * 避免「静默截断」再次发生（后续大数据量再改后端 SQL 聚合）。
 */
export const COCKPIT_PAGE_SIZE = 10000;
