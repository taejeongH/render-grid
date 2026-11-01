#!/bin/sh

#
# Copyright © 2015 the original authors.
#
# Licensed under the Apache License, Version 2.0 (the "License");
# you may not use this file except in compliance with the License.
# You may obtain a copy of the License at
#
#      https://www.apache.org/licenses/LICENSE-2.0
#
# Unless required by applicable law or agreed to in writing, software
# distributed under the License is distributed on an "AS IS" BASIS,
# WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
# See the License for the specific language governing permissions and
# limitations under the License.
#
# SPDX-License-Identifier: Apache-2.0
#

# Gradle이 생성한 POSIX용 실행 스크립트의 설명 주석을 한글로 정리했다.
# POSIX 호환 셸이 필요하며, 필요하면 ksh gradlew 또는 bash gradlew로 실행한다.
# 축소된 셸은 함수, 변수 확장, 명령 치환, case, command, set, ulimit 지원이 부족할 수 있다.
# Bash 전용 배열을 사용하지 않고 인수를 "$@"에 누적하여 Java에 전달한다.
# DEFAULT_JVM_OPTS, JAVA_OPTS, GRADLE_OPTS의 단어 분리는 아래에서 명시적으로 처리한다.
# AIX, Cygwin, Darwin, MinGW, NonStop 환경을 위한 처리를 포함한다.
# 원본 템플릿: https://github.com/gradle/gradle/blob/3d91ce3b8caaf77ad09f381f43615b715b53f72c/platforms/jvm/plugins-application/src/main/resources/org/gradle/api/internal/plugins/unixStartScript.txt

# APP_HOME을 설정한다.

# $0이 심볼릭 링크일 수 있으므로 실제 경로를 찾는다.
app_path=$0

# 여러 단계로 연결된 심볼릭 링크를 처리한다.
while
    APP_HOME=${app_path%"${app_path##*/}"}  # 끝의 /는 유지하며 앞쪽 경로가 없으면 빈 값이다.
    [ -h "$app_path" ]
do
    ls=$( ls -ld "$app_path" )
    link=${ls#*' -> '}
    case $link in             #(
      /*)   app_path=$link ;; #(
      *)    app_path=$APP_HOME$link ;;
    esac
done

# 일반적으로 사용되지 않는 변수이다.
# shellcheck disable=SC2034
APP_BASE_NAME=${0##*/}
# CDPATH 설정으로 발생하는 cd의 표준 출력을 버린다.
# 관련 문제: https://github.com/gradle/gradle/issues/25036
APP_HOME=$( cd -P "${APP_HOME:-./}" > /dev/null && printf '%s\n' "$PWD" ) || exit

# 사용 가능한 최대 파일 디스크립터 수를 사용한다. MAX_FD를 -1이 아닌 값으로 지정할 수도 있다.
MAX_FD=maximum

warn () {
    echo "$*"
} >&2

die () {
    echo
    echo "$*"
    echo
    exit 1
} >&2

# 운영체제별 처리 여부는 true 또는 false여야 한다.
cygwin=false
msys=false
darwin=false
nonstop=false
case "$( uname )" in                #(
  CYGWIN* )         cygwin=true  ;; #(
  Darwin* )         darwin=true  ;; #(
  MSYS* | MINGW* )  msys=true    ;; #(
  NONSTOP* )        nonstop=true ;;
esac



# JVM을 시작할 Java 실행 명령을 결정한다.
if [ -n "$JAVA_HOME" ] ; then
    if [ -x "$JAVA_HOME/jre/sh/java" ] ; then
        # AIX의 IBM JDK는 별도의 실행 파일 경로를 사용한다.
        JAVACMD=$JAVA_HOME/jre/sh/java
    else
        JAVACMD=$JAVA_HOME/bin/java
    fi
    if [ ! -x "$JAVACMD" ] ; then
        die "ERROR: JAVA_HOME is set to an invalid directory: $JAVA_HOME

Please set the JAVA_HOME variable in your environment to match the
location of your Java installation."
    fi
else
    JAVACMD=java
    if ! command -v java >/dev/null 2>&1
    then
        die "ERROR: JAVA_HOME is not set and no 'java' command could be found in your PATH.

Please set the JAVA_HOME variable in your environment to match the
location of your Java installation."
    fi
fi

# 가능하면 파일 디스크립터 제한을 높인다.
if ! "$cygwin" && ! "$darwin" && ! "$nonstop" ; then
    case $MAX_FD in #(
      max*)
        # POSIX sh에서는 ulimit -H 동작이 정의되지 않으므로 성공 여부를 확인한다.
        # shellcheck disable=SC2039,SC3045
        MAX_FD=$( ulimit -H -n ) ||
            warn "Could not query maximum file descriptor limit"
    esac
    case $MAX_FD in  #(
      '' | soft) :;; #(
      *)
        # POSIX sh에서는 ulimit -n 동작이 정의되지 않으므로 성공 여부를 확인한다.
        # shellcheck disable=SC2039,SC3045
        ulimit -n "$MAX_FD" ||
            warn "Could not set maximum file descriptor limit to $MAX_FD"
    esac
fi

# Java 실행 인수를 역순으로 모은다.
# 명령행 인수, 메인 클래스, 클래스 경로, 애플리케이션 이름, 필요한 모듈 경로와 JVM 환경 변수를 포함한다.

# Cygwin과 MSYS에서는 Java 실행 전에 경로를 Windows 형식으로 변환한다.
if "$cygwin" || "$msys" ; then
    APP_HOME=$( cygpath --path --mixed "$APP_HOME" )

    JAVACMD=$( cygpath --unix "$JAVACMD" )

    # /bin/sh에서 지원하는 문법으로 인수를 변환한다.
    for arg do
        if
            case $arg in                                #(
              -*)   false ;;                            # 옵션은 변경하지 않는다. #(
              /?*)  t=${arg#/} t=/${t%%/*}              # POSIX 파일 경로 형식이다.
                    [ -e "$t" ] ;;                      #(
              *)    false ;;
            esac
        then
            arg=$( cygpath --path --ignore --mixed "$arg" )
        fi
        # 인수 개수만큼 목록을 순환시켜 각 인수를 원래 위치에 돌려놓으며 필요한 경로만 변환한다.
        # for 반복 대상은 시작 전에 결정되므로 위치 매개변수 변경은 반복 횟수나 arg 값에 영향을 주지 않는다.
        shift                   # 기존 인수를 제거한다.
        set -- "$@" "$arg"      # 변환한 인수를 추가한다.
    done
fi


# 기본 JVM 옵션을 설정한다. JAVA_OPTS와 GRADLE_OPTS로 추가 옵션을 전달할 수 있다.
DEFAULT_JVM_OPTS='"-Xmx64m" "-Xms64m"'

# Java 실행 인수를 모은다. JVM 옵션 환경 변수의 셸 특수 문자는 이스케이프한다.
# 예를 들어 ${Hostname}은 환경 변수로 확장되지 않고 명령행의 문자열 자체로 전달된다.

set -- \
        "-Dorg.gradle.appname=$APP_BASE_NAME" \
        -jar "$APP_HOME/gradle/wrapper/gradle-wrapper.jar" \
        "$@"

# xargs가 없으면 실행을 중단한다.
if ! command -v xargs >/dev/null 2>&1
then
    die "xargs is not available"
fi

# xargs로 따옴표가 포함된 인수를 해석한다. -n1은 따옴표와 역슬래시를 제거하고 인수마다 한 줄씩 출력한다.
# Bash의 readarray 대신 POSIX 호환 처리를 사용한다.
# sed로 각 인수의 셸 특수 문자를 이스케이프한 뒤 eval과 set으로 인수 경계를 유지하며 복원한다.
# 환경 변수에 줄바꿈이나 짝이 맞지 않는 따옴표가 있으면 정상 처리할 수 없다.

eval "set -- $(
        printf '%s\n' "$DEFAULT_JVM_OPTS $JAVA_OPTS $GRADLE_OPTS" |
        xargs -n1 |
        sed ' s~[^-[:alnum:]+,./:=@_]~\\&~g; ' |
        tr '\n' ' '
    )" '"$@"'

exec "$JAVACMD" "$@"
