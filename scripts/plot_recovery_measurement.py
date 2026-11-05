"""#54의 실행별 완료시간과 관측 CPU 비율을 보고서 그림으로 출력한다."""

import argparse
import json
from pathlib import Path

import matplotlib
matplotlib.use('Agg')
import matplotlib.pyplot as plt
from matplotlib import font_manager


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('analysis', type=Path)
    parser.add_argument('output', type=Path)
    args = parser.parse_args()
    analysis = json.loads(args.analysis.read_text(encoding='utf-8'))
    available = {font.name for font in font_manager.fontManager.ttflist}
    fonts = [name for name in ('Malgun Gothic', 'Noto Sans CJK KR', 'NanumGothic') if name in available]
    korean = bool(fonts)
    if korean:
        plt.rcParams['font.family'] = fonts[0]
    plt.rcParams['axes.unicode_minus'] = False
    conditions = ('normal', 'worker_kill', 'network', 'server_restart')
    labels = ('정상', 'Worker 종료', '통신 단절', '서버 재시작') if korean else conditions
    colors = ('#267477', '#ae5940', '#7c6b9d', '#526e9e')
    fig, axes = plt.subplots(1, 2, figsize=(12, 4.8), layout='constrained')
    for index, condition in enumerate(conditions):
        group = [r for r in analysis['runs'] if r['condition'] == condition]
        for panel, (field, section) in enumerate((('job_created_to_finished_seconds', 'job'),
              ('worker_cpu_capacity_percent_observed_window', 'resources'))):
            values = [r[section][field] for r in group if r[section][field] is not None]
            offsets = [(i - (len(values) - 1) / 2) * .045 for i in range(len(values))]
            axes[panel].scatter([index + offset for offset in offsets], values,
                                color=colors[index], s=32, alpha=.85, zorder=3)
            if values:
                median = sorted(values)[len(values) // 2] if len(values) % 2 else sum(sorted(values)[len(values)//2-1:len(values)//2+1]) / 2
                axes[panel].plot([index - .23, index + .23], [median, median], color='#152c36', linewidth=2)
                axes[panel].text(index, max(values) + (4 if panel == 0 else 3), f'n={len(values)}', ha='center', fontsize=9)
    for axis in axes:
        axis.set_xticks(range(4), labels, fontsize=10)
        axis.set_ylim(bottom=0)
        axis.set_xlim(-.55, 3.55)
        axis.grid(axis='y', alpha=.2)
        axis.spines[['top', 'right']].set_visible(False)
    axes[0].set_title('실행별 Job 완료시간' if korean else 'Job completion time by run')
    axes[0].set_ylabel('초' if korean else 'seconds')
    axes[1].set_title('관측된 Worker CPU / 논리 CPU 12개' if korean else 'Observed Worker CPU / 12 logical CPUs')
    axes[1].set_ylabel('%')
    axes[1].set_ylim(0, max(100, axes[1].get_ylim()[1]))
    fig.suptitle('운영 초기값 · 실행별 관측값 · 같은 2프레임 입력' if korean else 'Initial settings · individual runs · same two frames', fontsize=14)
    fig.supxlabel('점: 개별 실행 · 검은 선: 중앙값 · CPU 공백은 보간하지 않음' if korean else 'Points: runs · dark lines: medians · CPU gaps are not interpolated', fontsize=9)
    fig.savefig(args.output, dpi=180, facecolor='white')
    print('matplotlib ' + matplotlib.__version__)


if __name__ == '__main__':
    main()
