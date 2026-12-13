"""G2/native/helper를 import하지 않고 공유 controller의 AST 경계를 검사한다."""
import sys
sys.dont_write_bytecode = True
import argparse
import ast
import hashlib
import json
from pathlib import Path


def function(tree, name):
    return next(n for n in tree.body if isinstance(n, ast.FunctionDef) and n.name == name)


def methods(tree, name):
    cls = next(n for n in tree.body if isinstance(n, ast.ClassDef) and n.name == name)
    return {n.name: n for n in cls.body if isinstance(n, ast.FunctionDef)}


def call_names(tree, attribute):
    return [n.args[0].value for n in ast.walk(tree) if isinstance(n, ast.Call)
            and isinstance(n.func, ast.Attribute) and n.func.attr == attribute
            and n.args and isinstance(n.args[0], ast.Constant)]


def analyze_calls(tree):
    """호출 대상의 제한적 별칭 분석이다. 동적 dispatch·임의 Python 의미론의 증명이 아니다."""
    forbidden_leaf = {'system', 'popen', 'Popen', 'spawn', 'spawnl', 'spawnle', 'spawnlp', 'spawnlpe',
        'spawnv', 'spawnve', 'spawnvp', 'spawnvpe', 'posix_spawn', 'posix_spawnp', 'fork', 'forkpty',
        'exec', 'eval', '__import__', 'execl', 'execle', 'execlp', 'execlpe', 'execv', 'execve', 'execvp',
        'execvpe', 'OpenProcess', 'WindowsScope', 'usage', 'startfile', 'create_subprocess_exec', 'create_subprocess_shell'}
    module_roots = {'os', 'subprocess', 'multiprocessing', 'builtins', '__builtins__', 'importlib', 'asyncio'}

    def tracked(value):
        # 데이터 객체의 속성 경로를 늘리지 않는다. 위험 namespace/callable과 getter만 전달한다.
        parts = value.split('.')
        return parts[0] in module_roots or any(part in forbidden_leaf for part in parts) or value == 'getattr'

    aliases = {}
    for node in ast.walk(tree):
        if isinstance(node, ast.Import):
            for alias in node.names:
                value = alias.name if alias.asname else alias.name.split('.')[0]
                if tracked(value):
                    aliases.setdefault(alias.asname or alias.name.split('.')[0], set()).add(value)
        elif isinstance(node, ast.ImportFrom) and node.module:
            for alias in node.names:
                value = node.module+'.'+alias.name
                if tracked(value):
                    aliases.setdefault(alias.asname or alias.name, set()).add(value)

    def resolve(node):
        if isinstance(node, ast.Name):
            return aliases.get(node.id, {node.id} if tracked(node.id) else set())
        if isinstance(node, ast.Attribute):
            values = {base+'.'+node.attr for base in resolve(node.value)}
            if not values and node.attr in forbidden_leaf:
                values = {'<unresolved-receiver>.'+node.attr}
            return {value for value in values if tracked(value)}
        if isinstance(node, ast.Call):
            targets = resolve(node.func)
            if targets & {'getattr', 'builtins.getattr'} and len(node.args) >= 2:
                key = node.args[1]
                suffix = key.value if isinstance(key, ast.Constant) and isinstance(key.value, str) else '<dynamic>'
                bases = resolve(node.args[0])
                if not bases and suffix in forbidden_leaf:
                    bases = {'<unresolved-receiver>'}
                return {base+'.'+suffix for base in bases if tracked(base+'.'+suffix)}
            # 일반 함수 호출 결과가 원래 module/callable 자체라는 가정은 하지 않는다.
            return set()
        if isinstance(node, ast.Subscript):
            bases = resolve(node.value)
            if any(base.split('.')[0] in module_roots for base in bases):
                key = node.slice
                suffix = key.value if isinstance(key, ast.Constant) and isinstance(key.value, str) else '<dynamic>'
                return {base+'.'+suffix for base in bases}
            return set()
        return set()

    # scope를 합쳐 보수적으로 합집합을 남긴다. shadow/reassign을 완전히 해석하지 않는다.
    truncated = False
    for _ in range(8):
        changed = False
        for node in ast.walk(tree):
            targets = node.targets if isinstance(node, ast.Assign) else [node.target] if isinstance(node, ast.AnnAssign) else []
            if not targets or node.value is None:
                continue
            values = resolve(node.value)
            for target in targets:
                if isinstance(target, ast.Name):
                    old = aliases.get(target.id, set())
                    bounded = {value for value in values if len(value) <= 256}
                    if len(old | bounded) > 32 or len(bounded) != len(values):
                        truncated = True
                        bounded = {'<indirect>'}
                    merged = old | bounded
                    if merged != old:
                        aliases[target.id] = merged
                        changed = True
        if not changed:
            break
    else:
        truncated = True

    forbidden, unresolved = [], []
    if truncated:
        forbidden.append({'line': 0, 'reason': 'ALIAS_ANALYSIS_BOUND_REACHED'})
    for node in ast.walk(tree):
        if not isinstance(node, ast.Call):
            continue
        targets = resolve(node.func)
        literal_leaf = node.func.id if isinstance(node.func, ast.Name) else node.func.attr if isinstance(node.func, ast.Attribute) else None
        reasons = set()
        if literal_leaf in forbidden_leaf:
            reasons.add('FORBIDDEN_CALLEE')
        for target in targets:
            if (any(part in forbidden_leaf for part in target.split('.')) or target.split('.')[0] in {'subprocess', 'multiprocessing'}
                    or target == 'importlib.import_module'):
                reasons.add('FORBIDDEN_RESOLVED_CALLEE')
            if '<dynamic>' in target and target.split('.')[0] in module_roots:
                reasons.add('DYNAMIC_DANGEROUS_RECEIVER')
        # 고정 문자열 WinAPI dispatcher/ctypes export의 OpenProcess 우회도 금지한다.
        if literal_leaf in {'call', 'invoke'} and node.args and isinstance(node.args[0], ast.Constant) and node.args[0].value == 'OpenProcess':
            reasons.add('FORBIDDEN_EXPORT_DISPATCH')
        if isinstance(node.func, ast.Subscript) and isinstance(node.func.slice, ast.Constant) and node.func.slice.value == 'OpenProcess':
            reasons.add('FORBIDDEN_EXPORT_SUBSCRIPT')
        if any(isinstance(arg, ast.Tuple) and arg.elts and isinstance(arg.elts[0], ast.Constant)
               and arg.elts[0].value == 'OpenProcess' for arg in node.args):
            reasons.add('FORBIDDEN_EXPORT_BINDING')
        if reasons:
            forbidden.append({'line': node.lineno, 'reasons': sorted(reasons)})
        if not targets or any('<' in target for target in targets):
            unresolved.append({'line': node.lineno, 'reason': 'DYNAMIC_CALL_TARGET_UNRESOLVED'})
    return {'forbidden': forbidden, 'unresolved': unresolved,
            'completeSemanticProof': False, 'aliasAnalysisTruncated': truncated,
            'aliasDomain': 'DANGEROUS_NAMESPACE_OR_CALLABLE_ONLY', 'trackedAliasCount': len(aliases)}


def collect_checks():
    folder = Path(__file__).parent
    names = ('g2_single_helper.py', 'g2_controller_contract.py', 'g2_job_list_contract.py',
             'g2_job_list_native.py', 'g2_marker_helper.py', 'g2_lifecycle_contract.py', 'g2_safety_contract.py')
    paths = [folder/name for name in names]
    trees = [ast.parse(p.read_text(encoding='utf-8'), filename=p.name) for p in paths]
    runner, shared, factory, native, helper, gate, safety = trees
    execute = function(runner, 'execute')
    owner = methods(runner, 'G2ControllerOwner')
    api = methods(runner, 'G2Api')
    native_methods = methods(native, 'NativeJobList')
    create_entry = function(native, 'try_create')
    protocol = function(shared, 'run_controller')
    calls = call_names(runner, 'call')
    native_calls = call_names(native, 'invoke')
    imports = {n.module for n in shared.body if isinstance(n, ast.ImportFrom)}
    no_top_calls = all(not any(isinstance(n, ast.Call) for row in t.body
                               if not isinstance(row, (ast.FunctionDef, ast.ClassDef, ast.Import, ast.ImportFrom, ast.If))
                               for n in ast.walk(row)) for t in trees)
    checks = {
        'seven_sources_ast_only': len(trees) == 7,
        'execute_gate_before_owner': ast.unparse(execute.body[0]) == 'blocked = execution_gate()'
             and isinstance(execute.body[1].body[-1], ast.Return),
        'entry_uses_shared_controller': 'run_controller(G2ControllerOwner(args, started))' in ast.unparse(execute),
        'shared_uses_real_factory_procedure': sum(isinstance(n, ast.Call) and isinstance(n.func, ast.Name)
             and n.func.id == 'create_suspended' for n in ast.walk(protocol)) == 1,
        'no_legacy_create_or_assign_callsite': calls.count('CreateProcessW') == calls.count('AssignProcessToJobObject') == 0,
        'legacy_dispatch_rejected': all(isinstance(api['call'].body[i].body[0], ast.Raise)
             and ast.unparse(api['call'].body[i].test) == "name == '"+name+"'"
             for i, name in enumerate(('CreateProcessW', 'AssignProcessToJobObject'))),
        'resume_single_callsite': calls.count('ResumeThread') == 1,
        'native_create_single_callsite': native_calls.count('CreateProcessW') == 1,
        'creation_backend_retained_before_factory': 'self.creation_backend = NativeJobList(self.job, self.budget, self.source_checkpoint)' in ast.unparse(owner['new_creation_backend']),
        'native_factory_entry_blocked': ast.unparse(create_entry.body[0]) == 'blocked = execution_gate()'
             and isinstance(create_entry.body[1].body[0], ast.Return),
        'native_constructor_dispatch_gate': all(ast.unparse(native_methods[n].body[0]) == 'deny_native()'
             for n in ('__init__', 'invoke', 'query_class9')),
        'owner_io_methods_guarded': all(ast.unparse(method.body[0]) == 'deny_native()' for method in owner.values()),
        'g2_api_constructor_guarded': ast.unparse(api['__init__'].body[0]) == 'deny_native()',
        'shared_has_no_os_imports': imports == {'copy', 'g2_job_list_contract', 'windows_job_model', 'g2_safety_contract'}
             and not any(isinstance(n, ast.Import) for n in ast.walk(shared)),
        'no_lookup_shell_or_old_jvm_route': not any(analyze_calls(t)['forbidden'] for t in (runner, shared, native, helper)),
        'no_module_level_runtime_calls': no_top_calls,
        'helper_isolated_and_no_reentry': all(text in paths[2].read_text(encoding='utf-8') for text in ("'-I'", "'-S'", "'-B'"))
             and not any(isinstance(n, ast.ImportFrom) and n.module in {'g2_single_helper','g1_empty_job','g2_job_list_native'} for n in ast.walk(helper)),
        'g1_execute_not_imported': not any(isinstance(n, ast.ImportFrom) and n.module == 'g1_empty_job'
             and any(a.name == 'execute' for a in n.names) for t in (runner,native) for n in ast.walk(t)),
        'fixed_job_list_flags': 'CREATE_FLAGS = 134742020' in ast.unparse(factory),
        'explicit_reference_retention': 'RETAINED_OWNERS.append(self)' in ast.unparse(owner['pin_references']),
        'native_dispatch_budget_bridge': 'guarded_native(self.budget, name, operation' in ast.unparse(native_methods['invoke']),
        'class9_budget_bridge': "guarded_native(self.budget, 'QueryInformationJobObject_CLASS9', operation)" in ast.unparse(native_methods['query_class9']),
        'factory_budget_is_required': not function(factory, 'create_suspended').args.defaults
             and function(factory, 'create_suspended').args.args[-1].arg == 'budget',
        'same_started_budget_and_cached_values': 'CooperativeBudget(started, time.monotonic)' in ast.unparse(owner['__init__'])
             and 'lease.process' in ast.unparse(owner['terminate']) and 'getattr(lease, role)' in ast.unparse(owner['close_child_handle']),
    }
    return checks, paths


def main():
    parser = argparse.ArgumentParser()
    parser.add_argument('--source-commit', required=True)
    parser.add_argument('--output', type=Path, required=True)
    args = parser.parse_args()
    checks, paths = collect_checks()
    report = {'kind': 'G2_CONTROLLER_AST_ONLY', 'sourceCommit': args.source_commit,
              'status': 'STATIC_G2_CHECKS_PASS' if all(checks.values()) else 'STATIC_G2_CHECKS_FAIL',
              'checks': checks, 'sourceHashes': {p.name: hashlib.sha256(p.read_bytes()).hexdigest() for p in paths},
              'g2Runs': 0, 'nativeProbeRuns': 0, 'helperRuns': 0, 'nativeModulesImported': False}
    raw = (json.dumps(report, indent=2)+'\n').encode('utf-8')
    with args.output.open('xb') as stream:
        stream.write(raw)
    print(json.dumps({'status': report['status'], 'checks': len(checks), 'passed': sum(checks.values()),
                      'rawSha256': hashlib.sha256(raw).hexdigest()}))
    return 0 if all(checks.values()) else 1


if __name__ == '__main__':
    raise SystemExit(main())
