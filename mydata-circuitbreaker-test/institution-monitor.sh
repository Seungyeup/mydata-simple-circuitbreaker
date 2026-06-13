#!/bin/bash

set -Eeuo pipefail
shopt -s nullglob

###############################################################################
# 설정
###############################################################################

# 시작할 때 읽을 기존 로그 줄 수
# 0으로 설정하면 실행 이후 새 로그만 처리
HISTORY_LINES="${HISTORY_LINES:-2000}"

# 경과시간 색상 기준(ms)
WARN_MS="${WARN_MS:-3000}"
CRITICAL_MS="${CRITICAL_MS:-5000}"

###############################################################################
# 필수 명령어 확인
###############################################################################

if ! command -v tail >/dev/null 2>&1; then
    echo "[ERROR] tail 명령어를 찾을 수 없습니다." >&2
    exit 1
fi

# RHEL 7.9의 awk는 일반적으로 GNU awk이지만 명시적으로 확인
if command -v gawk >/dev/null 2>&1; then
    AWK_BIN="gawk"
elif awk --version 2>&1 | grep -q "GNU Awk"; then
    AWK_BIN="awk"
else
    echo "[ERROR] GNU awk(gawk)가 필요합니다." >&2
    echo "설치 확인: rpm -q gawk" >&2
    exit 1
fi

###############################################################################
# 설정값 검증
###############################################################################

if ! [[ "${HISTORY_LINES}" =~ ^[0-9]+$ ]]; then
    echo "[ERROR] HISTORY_LINES는 0 이상의 숫자여야 합니다." >&2
    exit 1
fi

if ! [[ "${WARN_MS}" =~ ^[0-9]+$ ]]; then
    echo "[ERROR] WARN_MS는 숫자여야 합니다." >&2
    exit 1
fi

if ! [[ "${CRITICAL_MS}" =~ ^[0-9]+$ ]]; then
    echo "[ERROR] CRITICAL_MS는 숫자여야 합니다." >&2
    exit 1
fi

if (( WARN_MS >= CRITICAL_MS )); then
    echo "[ERROR] WARN_MS는 CRITICAL_MS보다 작아야 합니다." >&2
    exit 1
fi

###############################################################################
# 로그 파일 결정
###############################################################################

if (( $# > 0 )); then
    LOG_FILES=("$@")
else
    LOG_FILES=(./*.log)
fi

if (( ${#LOG_FILES[@]} == 0 )); then
    echo "[ERROR] 모니터링할 로그 파일이 없습니다." >&2
    echo
    echo "사용법:"
    echo "  $0 /app/log/*.log"
    echo
    echo "현재 디렉터리의 로그:"
    echo "  $0"
    exit 1
fi

###############################################################################
# 터미널 종료 처리
###############################################################################

restore_terminal()
{
    # 색상 초기화 및 커서 표시
    printf '\033[0m\033[?25h\n'
}

trap restore_terminal EXIT INT TERM

# 모니터링 중 커서 숨김
printf '\033[?25l'

###############################################################################
# 로그 모니터링
###############################################################################

tail -n "${HISTORY_LINES}" -F -- "${LOG_FILES[@]}" 2>/dev/null |
"${AWK_BIN}" \
    -v warn_ms="${WARN_MS}" \
    -v critical_ms="${CRITICAL_MS}" '
BEGIN {
    ESC     = sprintf("%c", 27)

    CLEAR   = ESC "[2J" ESC "[H"
    RESET   = ESC "[0m"
    BOLD    = ESC "[1m"

    RED     = ESC "[31m"
    YELLOW  = ESC "[33m"
    GREEN   = ESC "[32m"
    CYAN    = ESC "[36m"
    GRAY    = ESC "[90m"

    # GNU awk 배열 정렬
    PROCINFO["sorted_in"] = "@ind_str_asc"
}

###############################################################################
# 문자열 앞뒤 공백 제거
###############################################################################
function trim(value) {
    sub(/^[[:space:]]+/, "", value)
    sub(/[[:space:]]+$/, "", value)

    return value
}

###############################################################################
# 로그에서 특정 필드 추출
#
# 예:
# [기관코드] : B1AAAR0000, [상태] : ALLOWED/SUCCESS
###############################################################################
function get_field(line, key, pattern, remain) {
    pattern = "\\[" key "\\][[:space:]]*:[[:space:]]*"

    if (!match(line, pattern)) {
        return ""
    }

    remain = substr(line, RSTART + RLENGTH)

    # 다음 필드의 ", [" 직전까지 추출
    if (match(remain, /,[[:space:]]*\[/)) {
        remain = substr(remain, 1, RSTART - 1)
    }

    return trim(remain)
}

###############################################################################
# 경과시간을 숫자로 변환
# 488, 488ms, 488 ms 모두 처리
###############################################################################
function parse_latency(value, number) {
    number = value

    gsub(/[[:space:]]/, "", number)
    sub(/[mM][sS]$/, "", number)

    if (number ~ /^[0-9]+([.][0-9]+)?$/) {
        return number + 0
    }

    return -1
}

###############################################################################
# 상태에 따른 표시 색상
###############################################################################
function get_color(level, current_status, latency) {
    # 명시적인 장애 및 차단 상태
    if (
        level ~ /(BLOCK|DENY|CRITICAL|SEVERE|ERROR)/ ||
        current_status ~ /(FAIL|DENY|BLOCK|TIMEOUT|ERROR|REJECT)/
    ) {
        return RED
    }

    # 경과시간 임계치
    if (latency >= critical_ms) {
        return RED
    }

    if (
        level ~ /(WARN|CAUTION|DELAY|LIMIT)/ ||
        current_status ~ /(WARN|DELAY)/ ||
        latency >= warn_ms
    ) {
        return YELLOW
    }

    if (
        level ~ /NORMAL/ &&
        current_status ~ /(SUCCESS|ALLOWED)/
    ) {
        return GREEN
    }

    return YELLOW
}

###############################################################################
# 값이 없을 때 - 표시
###############################################################################
function default_value(value) {
    if (value == "") {
        return "-"
    }

    return value
}

###############################################################################
# 대시보드 출력
###############################################################################
function draw_dashboard(
    code,
    average,
    age,
    color,
    display_status,
    display_level,
    display_expiry
) {
    printf "%s", CLEAR

    printf "%s%s기관 외부호출 실시간 모니터링%s\n", BOLD, CYAN, RESET

    printf "기준시각: %s", strftime("%Y-%m-%d %H:%M:%S")
    printf "  경고: %dms", warn_ms
    printf "  위험: %dms 이상\n\n", critical_ms

    printf "%-12s %-22s %-13s %8s %8s %8s %-14s %-8s %6s %8s\n",
        "INST_CODE",
        "STATUS",
        "BLOCK_LEVEL",
        "LAST_MS",
        "AVG_MS",
        "MAX_MS",
        "BLOCK_EXPIRES",
        "UPDATED",
        "AGE",
        "COUNT"

    printf "%s\n",
        "-------------------------------------------------------------------------------------------------------------------------------"

    institution_count = 0

    for (code in status) {
        institution_count++

        if (latency_count[code] > 0) {
            average = latency_sum[code] / latency_count[code]
        } else {
            average = 0
        }

        age = systime() - updated_epoch[code]

        color = get_color(
            block_level[code],
            status[code],
            last_latency_number[code]
        )

        display_status = default_value(status[code])
        display_level  = default_value(block_level[code])
        display_expiry = default_value(block_expiry[code])

        # 표시 길이 제한
        display_status = substr(display_status, 1, 22)
        display_level  = substr(display_level, 1, 13)
        display_expiry = substr(display_expiry, 1, 14)

        printf "%-12s ", code

        printf "%s%-22s%s ", color, display_status, RESET
        printf "%s%-13s%s ", color, display_level, RESET

        if (last_latency_number[code] >= 0) {
            printf "%s%8.0f%s ",
                color,
                last_latency_number[code],
                RESET
        } else {
            printf "%8s ", "-"
        }

        if (latency_count[code] > 0) {
            printf "%8.1f %8.0f ",
                average,
                max_latency[code]
        } else {
            printf "%8s %8s ", "-", "-"
        }

        printf "%-14s %-8s %5ds %8d\n",
            display_expiry,
            updated_at[code],
            age,
            request_count[code]
    }

    printf "\n"

    if (institution_count == 0) {
        printf "%s아직 수집된 기관 로그가 없습니다.%s\n", YELLOW, RESET
    } else {
        printf "기관 수: %d", institution_count
        printf "  전체 처리 건수: %d\n", total_count
    }

    printf "%sCtrl+C를 누르면 종료됩니다.%s\n", GRAY, RESET

    fflush()
}

###############################################################################
# 대상 로그 처리
###############################################################################

index($0, "ApiExternalCall Result") {
    institution    = get_field($0, "기관코드")
    current_status = get_field($0, "상태")
    current_level  = get_field($0, "차단레벨")
    current_expiry = get_field($0, "차단만료시각")
    current_latency = get_field($0, "경과시간")

    # 기관코드 없는 로그 제외
    if (institution == "") {
        next
    }

    latency_number = parse_latency(current_latency)

    status[institution]        = current_status
    block_level[institution]   = current_level
    block_expiry[institution]  = current_expiry

    last_latency[institution]        = current_latency
    last_latency_number[institution] = latency_number

    updated_at[institution]    = strftime("%H:%M:%S")
    updated_epoch[institution] = systime()

    request_count[institution]++
    total_count++

    # 경과시간이 정상적인 숫자인 경우에만 통계 계산
    if (latency_number >= 0) {
        latency_sum[institution] += latency_number
        latency_count[institution]++

        if (
            !(institution in max_latency) ||
            latency_number > max_latency[institution]
        ) {
            max_latency[institution] = latency_number
        }
    }

    draw_dashboard()
}
'