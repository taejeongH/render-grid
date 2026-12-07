"""G2/helper를 import하거나 실행하지 않고 고정 소스 경계를 AST로 확인한다."""
import sys

sys.dont_write_bytecode=True
import argparse
import ast
import hashlib
import json
from pathlib import Path

EXTRA_EXPECTED={'CreateProcessW','AssignProcessToJobObject','ResumeThread','IsProcessInJob','GetProcessId',
                'GetProcessTimes','WaitForSingleObject','GetExitCodeProcess','QueryFullProcessImageNameW','TerminateProcess'}
DENIED={'Popen','OpenProcess','NtQueryInformationProcess','system','exec','eval','__import__','usage','WindowsScope'}


def imports(tree):
    result=set()
    for node in ast.walk(tree):
        if isinstance(node,ast.Import):result.update(a.name for a in node.names)
        if isinstance(node,ast.ImportFrom):result.add(node.module)
    return result


def declaration(tree,name):
    return ast.literal_eval(next(n.value for n in tree.body if isinstance(n,ast.Assign)
        and any(isinstance(t,ast.Name) and t.id==name for t in n.targets)))


def no_top_level_calls(tree):
    return not any(isinstance(n,ast.Call) for row in tree.body
        if not isinstance(row,(ast.FunctionDef,ast.ClassDef,ast.Import,ast.ImportFrom,ast.If)) for n in ast.walk(row))


def main():
    parser=argparse.ArgumentParser();parser.add_argument('--source-commit',required=True)
    parser.add_argument('--output',type=Path,required=True);args=parser.parse_args()
    folder=Path(__file__).parent
    paths=[folder/name for name in ('g2_single_helper.py','g2_marker_helper.py','g1_empty_job.py','windows_job_model.py')]
    trees=[ast.parse(p.read_text(encoding='utf-8'),filename=p.name) for p in paths]
    runner,helper,g1,model=trees
    calls=[n for n in ast.walk(runner) if isinstance(n,ast.Call)]
    dispatch=[n for n in calls if isinstance(n.func,ast.Attribute) and n.func.attr=='call']
    values=[n.args[0].value if n.args and isinstance(n.args[0],ast.Constant) else None for n in dispatch]
    extras=set(declaration(runner,'EXTRA_API'));allowed=set(declaration(g1,'API_NAMES'))|extras
    signatures=next(n.value for n in ast.walk(runner) if isinstance(n,ast.Assign)
        and any(isinstance(t,ast.Name) and t.id=='signatures' for t in n.targets))
    identifiers={n.id for tree in (runner,helper) for n in ast.walk(tree) if isinstance(n,ast.Name)}
    attrs={n.attr for tree in (runner,helper) for n in ast.walk(tree) if isinstance(n,ast.Attribute)}
    create=next(n for n in dispatch if n.args[0].value=='CreateProcessW')
    helper_calls={n.func.attr for n in ast.walk(helper) if isinstance(n,ast.Call) and isinstance(n.func,ast.Attribute)}
    run_main=next(n for n in runner.body if isinstance(n,ast.FunctionDef) and n.name=='main')
    guard=next(n for n in run_main.body if isinstance(n,ast.If) and 'execute_g2' in ast.unparse(n.test))
    execute_call=next(n for n in ast.walk(run_main) if isinstance(n,ast.Call) and isinstance(n.func,ast.Name) and n.func.id=='execute')
    child_snapshot=next(n for n in runner.body if isinstance(n,ast.FunctionDef) and n.name=='child_snapshot')
    accounting_guards=sorted(n.lineno for n in ast.walk(child_snapshot) if isinstance(n,ast.Call)
                            and isinstance(n.func,ast.Name) and n.func.id=='verify_accounting')
    pid_reads=sorted(n.lineno for n in ast.walk(child_snapshot) if isinstance(n,ast.Call)
                    and isinstance(n.func,ast.Name) and n.func.id=='read_pids')
    checks={
        'four_sources_ast_only':len(trees)==4,
        'extra_exports_and_signatures_fixed':extras==EXTRA_EXPECTED=={k.value for k in signatures.keys},
        'constant_native_dispatch_allowlist':all(value in allowed for value in values),
        'one_create_assign_resume_site':all(values.count(name)==1 for name in ('CreateProcessW','AssignProcessToJobObject','ResumeThread')),
        'create_site_not_in_loop':not any(create in list(ast.walk(n)) for n in ast.walk(runner) if isinstance(n,(ast.For,ast.While))),
        'suspended_no_window_flags':declaration(runner,'CREATION_FLAGS')==0x08000004,
        'no_handle_inheritance':isinstance(create.args[5],ast.Constant) and create.args[5].value is False,
        'no_denied_process_lookup_or_shell_route':not ((identifiers|attrs)&DENIED),
        'runner_import_allowlist':imports(runner)<={'sys','argparse','ctypes','ctypes.wintypes','hashlib','json','ntpath','pathlib','time','g1_empty_job','g2_lifecycle_contract'},
        'helper_import_allowlist':imports(helper)<={'sys','argparse','hashlib','json','os','pathlib','time'},
        'helper_no_native_binding_or_creation':not (helper_calls & (EXTRA_EXPECTED|{'WinDLL','call','Popen','spawn','system'})),
        'no_module_level_execution':all(no_top_level_calls(t) for t in trees),
        'explicit_g2_and_risk_guard': 'accept_cooperative_timeout_risk' in ast.unparse(guard.test) and execute_call.lineno>guard.end_lineno,
        'fixed_helper_isolated_protocol':all(flag in Path(paths[0]).read_text(encoding='utf-8') for flag in ("'-I'","'-S'","'-B'","'g2_marker_helper.py'")),
        'no_old_jvm_runner_or_legacy_usage_import':not ({'windows_e2e_scope','windows_job_diagnostics','test_source_session_jupiter'} & imports(runner)),
        'no_helper_reentry_import':not ({'g2_single_helper','g1_empty_job','ctypes','subprocess','socket'} & imports(helper)),
        'accounting_failure_guard_precedes_pid_or_actor_progress':len(accounting_guards)==2 and len(pid_reads)==1
             and accounting_guards[0]<pid_reads[0]<accounting_guards[1],
    }
    report={'schemaVersion':1,'kind':'G2_AST_STATIC_ONLY_NOT_EXECUTION','sourceCommit':args.source_commit,
            'status':'STATIC_G2_CHECKS_PASS' if all(checks.values()) else 'STATIC_G2_CHECKS_FAIL',
            'checks':checks,'nativeAllowlist':sorted(allowed),'g2Runs':0,'helperRuns':0,'nativeProbeRuns':0,
            'javaRuns':0,'junitRuns':0,'compilations':0,'runtimeModuleImported':False,
            'sourceHashes':{p.name:hashlib.sha256(p.read_bytes()).hexdigest() for p in paths},
            'checkerSha256':hashlib.sha256(Path(__file__).read_bytes()).hexdigest(),
            'pythonVersion':list(sys.version_info[:3]),'dontWriteBytecode':sys.dont_write_bytecode,
            'nativeBehavior':'NOT_TESTED','priorG1Reclassified':False,'junit17':'NOT_TESTED'}
    raw=(json.dumps(report,indent=2)+'\n').encode('utf-8')
    with args.output.open('xb') as stream:stream.write(raw)
    print(json.dumps({'status':report['status'],'checks':len(checks),'passed':sum(checks.values()),
                      'rawSha256':hashlib.sha256(raw).hexdigest(),'g2Runs':0}))
    return 0 if all(checks.values()) else 1


if __name__=='__main__':raise SystemExit(main())
