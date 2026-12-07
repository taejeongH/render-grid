"""G1 코드를 import/실행하지 않고 AST와 고정 API 경계만 검사한다."""
import sys

sys.dont_write_bytecode = True
import argparse
import ast
import hashlib
import json
from pathlib import Path

EXPECTED_API = {'CreateJobObjectW', 'SetInformationJobObject', 'QueryInformationJobObject', 'CloseHandle',
                'GetCurrentProcess', 'GetProcessAffinityMask', 'GetVolumeInformationW',
                'GlobalMemoryStatusEx', 'GetDiskFreeSpaceExW'}
FORBIDDEN = {'Popen', 'CreateProcess', 'CreateProcessW', 'CreateProcessA', 'spawn', 'OpenProcess',
             'IsProcessInJob', 'GetProcessTimes', 'GetExitCodeProcess', 'QueryFullProcessImageNameW',
             'WindowsScope', 'usage', 'system', 'exec', 'eval', '__import__', 'cast', 'from_address'}


def imports(tree):
    result = set()
    for node in ast.walk(tree):
        if isinstance(node, ast.Import): result.update(alias.name for alias in node.names)
        elif isinstance(node, ast.ImportFrom): result.add(node.module)
    return result


def integer_expression(node):
    if isinstance(node, ast.Constant) and type(node.value) is int: return node.value
    if isinstance(node, ast.BinOp) and isinstance(node.op, (ast.Mult, ast.Pow)):
        left, right = integer_expression(node.left), integer_expression(node.right)
        return left * right if isinstance(node.op, ast.Mult) else left ** right
    raise ValueError('허용하지 않은 정적 정수 식입니다.')


def main():
    parser = argparse.ArgumentParser()
    parser.add_argument('--source-commit', required=True)
    parser.add_argument('--output', type=Path, required=True)
    args = parser.parse_args()
    folder = Path(__file__).parent
    paths = [folder/'g1_empty_job.py', folder/'windows_job_model.py']
    trees = [ast.parse(p.read_text(encoding='utf-8'), filename=p.name) for p in paths]
    g1, model = trees
    declarations = {node.targets[0].id: node.value for node in g1.body
                    if isinstance(node, ast.Assign) and isinstance(node.targets[0], ast.Name)}
    api = set(ast.literal_eval(declarations['API_NAMES']))
    calls = [n for n in ast.walk(g1) if isinstance(n, ast.Call)]
    named_calls = {n.func.id for n in calls if isinstance(n.func, ast.Name)}
    attribute_calls = {n.func.attr for n in calls if isinstance(n.func, ast.Attribute)}
    api_calls = [n for n in calls if isinstance(n.func, ast.Attribute) and n.func.attr == 'call']
    runtime_exports_fixed = all(n.args and isinstance(n.args[0], ast.Constant)
                                and n.args[0].value in EXPECTED_API for n in api_calls)
    signature_maps = [n for n in ast.walk(g1) if isinstance(n, ast.Assign)
                       and any(isinstance(t, ast.Name) and t.id == 'signatures' for t in n.targets)]
    signatures = {key.value for key in signature_maps[0].value.keys}
    top_level_calls = []
    for node in g1.body:
        if isinstance(node, (ast.FunctionDef, ast.ClassDef, ast.Import, ast.ImportFrom, ast.If)): continue
        top_level_calls.extend(n for n in ast.walk(node) if isinstance(n, ast.Call))
    api_types = [n for n in ast.walk(g1) if isinstance(n, ast.Call) and isinstance(n.func, ast.Attribute) and n.func.attr == 'WinDLL']
    main_function = next(n for n in g1.body if isinstance(n, ast.FunctionDef) and n.name == 'main')
    explicit_guard = next(n for n in main_function.body if isinstance(n, ast.If)
                           and 'execute_g1' in ast.unparse(n.test))
    execute_calls = [n for n in ast.walk(main_function) if isinstance(n, ast.Call)
                     and isinstance(n.func, ast.Name) and n.func.id == 'execute']
    checks = {
        'ast_parsed_two_sources': len(trees) == 2,
        'fixed_nine_exports': api == signatures == EXPECTED_API,
        'all_native_dispatch_names_are_constant': runtime_exports_fixed,
        'no_forbidden_process_detail_or_creation_calls': not ((named_calls | attribute_calls) & FORBIDDEN),
        'g1_import_allowlist': imports(g1) <= {'sys', 'argparse', 'ctypes', 'ctypes.wintypes', 'hashlib', 'json', 'pathlib', 'time', 'windows_job_model'},
        'model_imports_pure_only': imports(model) <= {'copy', 'struct'},
        'no_module_level_execution': not top_level_calls,
        'constant_kernel32_binding_only': len(api_types) == 1 and ast.literal_eval(api_types[0].args[0]) == 'kernel32',
        'explicit_execution_and_native_risk_guard': 'accept_cooperative_timeout_risk' in ast.unparse(explicit_guard.test)
             and any(isinstance(n, ast.Return) for n in ast.walk(explicit_guard))
             and len(execute_calls) == 1 and execute_calls[0].lineno > explicit_guard.end_lineno,
        'first_limits_are_exact_no_three_gib_helper': ast.literal_eval(declarations['FLAGS']) == 0x2218
             and not ('windows_e2e_scope' in imports(g1) or 'windows_job_diagnostics' in imports(g1)),
        'budgets_are_fixed': integer_expression(declarations['MEMORY']) == 512*1024**2
             and integer_expression(declarations['HOST']) == 16*1024**2,
        'one_limit_set_and_one_close_site': sum(n.args[0].value == 'SetInformationJobObject' for n in api_calls) == 1
             and sum(n.args[0].value == 'CloseHandle' for n in api_calls) == 1,
        'no_bytecode_requested': any(isinstance(n, ast.Assign) and isinstance(n.targets[0], ast.Attribute)
             and n.targets[0].attr == 'dont_write_bytecode' and isinstance(n.value, ast.Constant) and n.value.value is True for n in g1.body),
    }
    report = {'schemaVersion': 1, 'kind': 'AST_STATIC_ONLY_NOT_G1_EXECUTION', 'sourceCommit': args.source_commit,
              'status': 'STATIC_CHECKS_PASS' if all(checks.values()) else 'STATIC_CHECKS_FAIL',
              'checks': checks, 'apiAllowlist': sorted(api), 'g1Runs': 0, 'jobProbeRuns': 0, 'jvmRuns': 0,
              'runtimeApiImported': False, 'sourceHashes': {p.name: hashlib.sha256(p.read_bytes()).hexdigest() for p in paths},
              'checkerSha256': hashlib.sha256(Path(__file__).read_bytes()).hexdigest(),
              'pythonVersion': list(sys.version_info[:3]), 'dontWriteBytecode': sys.dont_write_bytecode,
              'limitsUnchanged': True, 'nativeBehavior': 'NOT_TESTED', 'junit17': 'NOT_TESTED'}
    raw = (json.dumps(report, indent=2)+'\n').encode('utf-8')
    with args.output.open('xb') as stream: stream.write(raw)
    print(json.dumps({'status': report['status'], 'checks': len(checks), 'passed': sum(checks.values()),
                      'rawSha256': hashlib.sha256(raw).hexdigest(), 'g1Runs': 0}))
    return 0 if all(checks.values()) else 1


if __name__ == '__main__':
    raise SystemExit(main())
