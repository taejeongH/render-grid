"""미도달 writer 조건의 AST와 기존 Fake handoff만 검사한다. native 두 함수는 호출하지 않는다."""
import ast
from pathlib import Path
import sys
import controller_self_windows as sensor
from controller_os_observation import ObservationJournal, SensorError
from test_w_sensor0_provenance import Fake, context


class Tests:
    def equal(self, expected, actual):
        if expected != actual: raise AssertionError('기대값과 실제값이 다릅니다.')
    def nodes(self):
        if not hasattr(self,'tree'):
            self.tree=ast.parse(Path(sensor.__file__).read_text(encoding='utf-8'))
        bind=next(node for node in self.tree.body if isinstance(node,ast.FunctionDef) and node.name=='bind_windows')
        create=next(node for node in bind.body if isinstance(node,ast.FunctionDef) and node.name=='create_owner')
        cls=next(node for node in self.tree.body if isinstance(node,ast.ClassDef) and node.name=='SensorInvocation')
        mint=next(node for node in cls.body if isinstance(node,ast.FunctionDef) and node.name=='_from_native')
        return bind,create,mint
    def guard(self, function):
        matches=[node.value for node in function.body if isinstance(node,ast.Expr)
                 and isinstance(node.value,ast.Call) and isinstance(node.value.func,ast.Name)
                 and node.value.func.id=='check' and len(node.value.args)==2
                 and isinstance(node.value.args[1],ast.Constant) and node.value.args[1].value=='WRITER'
                 and any(isinstance(part,ast.Attribute) and part.attr=='writer' for part in ast.walk(node.value.args[0]))]
        self.equal(1,len(matches)); return matches[0]
    def predicate(self, function, journal, writer):
        # 함수 본문 대신 허용 AST 노드로 제한한 조건식만 평가한다.
        expression=ast.Expression(body=self.guard(function).args[0])
        allowed=(ast.Expression,ast.BoolOp,ast.And,ast.Or,ast.Compare,ast.Is,
                 ast.Name,ast.Load,ast.Attribute,ast.Constant,ast.Call)
        self.equal(True,len(list(ast.walk(expression)))<50)
        for node in ast.walk(expression):
            self.equal(True,isinstance(node,allowed))
            if isinstance(node,ast.Name): self.equal(True,node.id in ('journal','writer','ObservationJournal','type','callable'))
            if isinstance(node,ast.Constant): self.equal(None,node.value)
            if isinstance(node,ast.Attribute):
                self.equal('writer',node.attr); self.equal(True,isinstance(node.value,ast.Name)); self.equal('journal',node.value.id)
            if isinstance(node,ast.Call):
                self.equal(True,isinstance(node.func,ast.Name)); self.equal(True,node.func.id in ('type','callable'))
                self.equal(1,len(node.args)); self.equal([],node.keywords)
                self.equal(True,isinstance(node.args[0],ast.Name))
                self.equal('journal' if node.func.id=='type' else 'writer',node.args[0].id)
        return eval(compile(ast.fix_missing_locations(expression),'<writer-contract-only>','eval'),
                    {'__builtins__':{},'type':type,'callable':callable,'ObservationJournal':ObservationJournal},
                    {'journal':journal,'writer':writer})
    def invoke(self, journal, builder, fake, ctx=None, expected=None):
        clock=fake.clock
        return sensor.call_preowner(journal,builder,context() if ctx is None else ctx,
            context() if expected is None else expected,clock,clock,now_unix_ms=100_010,
            expected_bytes=None if journal.writer is None else 100)
    def owner(self, fake, journal):
        owner=fake.owner(); owner._journal=journal; return owner
    def test_ast_unconditional_gates(self):
        bind,_,mint=self.nodes(); expected=ast.parse("raise SensorError('WINDOWS_SENSOR_BIND_BLOCKED')").body[0]
        for function in (bind,mint):
            self.equal(ast.dump(expected),ast.dump(function.body[0]))
            self.equal(True,all(isinstance(value,ast.Constant) and value.value is None for value in function.args.kw_defaults))
    def test_writer_condition_none_callable_invalid(self):
        _,create,mint=self.nodes(); f=Fake(); writer=f.writer
        for function in (create,mint):
            self.equal(True,self.predicate(function,ObservationJournal(None),None))
            self.equal(True,self.predicate(function,ObservationJournal(writer),writer))
            for invalid in (False,0,'writer',{}):
                journal=ObservationJournal(None); journal.writer=invalid
                self.equal(False,self.predicate(function,journal,invalid))
            for invalid in (None,object(),False,{}):
                self.equal(False,self.predicate(function,invalid,None))
        self.equal([],f.writes); self.equal([],f.calls)
    def test_writer_identity_mismatch(self):
        _,create,mint=self.nodes(); f=Fake(); writer=f.writer; other=f.writer
        self.equal(False,writer is other)
        for function in (create,mint):
            self.equal(False,self.predicate(function,ObservationJournal(writer),other))
            self.equal(False,self.predicate(function,ObservationJournal(writer),None))
            self.equal(False,self.predicate(function,ObservationJournal(None),writer))
    def test_ast_no_journal_or_double_preowner(self):
        bind,_,mint=self.nodes()
        for function in (bind,mint):
            self.equal(0,len([node for node in ast.walk(function) if isinstance(node,ast.Call)
                and isinstance(node.func,ast.Name) and node.func.id=='ObservationJournal']))
        calls=[node for node in ast.walk(bind) if isinstance(node,ast.Call)
               and isinstance(node.func,ast.Name) and node.func.id=='call_preowner']
        self.equal(1,len(calls)); self.equal(True,isinstance(bind.body[-1],ast.Return))
        self.equal(True,bind.body[-1].value is calls[0]); self.equal('journal',calls[0].args[0].id)
        self.equal('create_owner',calls[0].args[1].id)
    def test_ast_guard_order_and_journal_borrow(self):
        _,create,mint=self.nodes()
        self.equal(ast.dump(self.guard(create).args[0]),ast.dump(self.guard(mint).args[0]))
        native_import=next(node for node in create.body if isinstance(node,ast.Import))
        self.equal(True,self.guard(create).lineno<native_import.lineno)
        assignment=next(node for node in mint.body if isinstance(node,ast.Assign)
            and any(isinstance(part,ast.Attribute) and part.attr=='_journal' for target in node.targets for part in ast.walk(target)))
        self.equal(True,self.guard(mint).lineno<assignment.lineno)
        self.equal('journal',assignment.value.elts[1].id)
    def test_handoff_none_staging(self):
        f=Fake(); journal=ObservationJournal(None); owner=self.owner(f,journal)
        result=self.invoke(journal,lambda mark:owner,f)
        self.equal(dict,type(result)); self.equal(True,result['owner'] is owner)
        self.equal(True,result['journal'] is journal); self.equal(True,result['ownerReturned'])
        self.equal(None,result['error']); self.equal(False,result['complete']); self.equal('NOT_ADMITTED',result['admission'])
        self.equal([],f.calls); self.equal([],f.writes)
    def test_handoff_callable_legacy(self):
        f=Fake(); writer=f.writer; journal=ObservationJournal(writer); owner=self.owner(f,journal)
        result=self.invoke(journal,lambda mark:owner,f)
        self.equal(True,result['owner'] is owner); self.equal(True,journal.writer is writer)
        self.equal([],f.writes); self.equal([],f.calls)
    def test_preowner_one_shot(self):
        f=Fake(); journal=ObservationJournal(None); calls=[]
        def builder(mark): calls.append(1); return self.owner(f,journal)
        result=self.invoke(journal,builder,f); self.equal(True,result['ownerReturned'])
        result=self.invoke(journal,builder,f)
        self.equal('CAPTURE_RETRY_DENIED',result['error'].code); self.equal([1],calls)
        self.equal(False,result['ownerReturned']); self.equal([],journal.records)
    def test_wrong_owner_journal_same_none(self):
        f=Fake(); journal=ObservationJournal(None); different=ObservationJournal(None)
        result=self.invoke(journal,lambda mark:self.owner(f,different),f)
        self.equal('INVOCATION_OWNER_MISMATCH',result['error'].code)
        self.equal(None,result['owner']); self.equal(True,result['journal'] is journal)
        self.equal(1,len(journal.records)); self.equal([],different.records)
    def test_nested_handoff_rejected(self):
        f=Fake(); journal=ObservationJournal(None)
        result=self.invoke(journal,lambda mark:{'owner':self.owner(f,journal),'journal':journal},f)
        self.equal('INVOCATION_OWNER_MISMATCH',result['error'].code); self.equal(False,result['ownerReturned'])
    def test_context_source_mismatch_before_builder(self):
        f=Fake(); journal=ObservationJournal(None); ctx=context(); ctx['sourceCommit']='d'*40; calls=[]
        result=self.invoke(journal,lambda mark:calls.append(1),f,ctx=ctx)
        self.equal('CONTEXT_MISMATCH',result['error'].code); self.equal([],calls)
    def test_invalid_run_before_builder(self):
        f=Fake(); journal=ObservationJournal(None); ctx=context(); ctx['runId']='bad'; calls=[]
        result=self.invoke(journal,lambda mark:calls.append(1),f,ctx=ctx,expected=ctx)
        self.equal('CONTEXT_IDENTITY',result['error'].code); self.equal([],calls); self.equal([],journal.records)
    def test_returned_owner_context_mismatch(self):
        f=Fake(); journal=ObservationJournal(None); owner=self.owner(f,journal); owner._context['sourceCommit']='d'*40
        result=self.invoke(journal,lambda mark:owner,f)
        self.equal('INVOCATION_OWNER_MISMATCH',result['error'].code); self.equal(None,result['owner'])
    def test_import_absence_native_proof_false(self):
        for name in ('ctypes','psutil','subprocess','g1_empty_job','g2_single_helper','g2_job_list_native','w_sensor0_filesystem'):
            self.equal(False,name in sys.modules)
        f=Fake(); journal=ObservationJournal(None); owner=self.owner(f,journal)
        for key in ('nativeExecutionProven','apiExecutionVerified','sourceAttested','runtimeImageAttested'):
            self.equal(False,owner.summary()[key])
        self.equal([],f.calls); self.equal([],f.writes)


if __name__=='__main__':
    suite=Tests(); names=sorted(name for name in dir(suite) if name.startswith('test_')); passed=0
    for name in names:
        try:
            getattr(suite,name)(); passed+=1; print('PASS '+name)
        except BaseException as failure:
            failed=int(isinstance(failure,AssertionError)); errors=1-failed
            print('FAIL '+name+' '+type(failure).__name__)
            print('SUMMARY planned='+str(len(names))+' pass='+str(passed)+' fail='+str(failed)
                  +' errors='+str(errors)+' skip=0 not_run='+str(len(names)-passed-1))
            raise SystemExit(1)
    print('SUMMARY planned='+str(len(names))+' pass='+str(passed)+' fail=0 errors=0 skip=0 not_run=0 PASS_SYNTHETIC_ONLY')