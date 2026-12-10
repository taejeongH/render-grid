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
    identifiers = {n.id for t in (runner, shared, native, helper) for n in ast.walk(t) if isinstance(n, ast.Name)}
    identifiers |= {n.attr for t in (runner, shared, native, helper) for n in ast.walk(t) if isinstance(n, ast.Attribute)}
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
        'no_lookup_shell_or_old_jvm_route': not identifiers & {'OpenProcess','Popen','spawn','system','WindowsScope','usage','eval','exec','__import__'},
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
