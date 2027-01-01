"""Compile historical probes in isolation; never mix conflicting historical classes."""
from pathlib import Path
from concurrent.futures import ThreadPoolExecutor
import json
import hashlib
import os
import re
import shutil
import subprocess
import zipfile

BASE=Path(__file__).resolve().parent
TESTS=BASE.parent


def run(args,java,classes,output,execute,results,save):
    probes=json.loads((BASE/'manifest.json').read_text(encoding='utf-8'))['probes']
    migrated={}
    maintained_helpers={}
    ported, required = {}, {}
    if not args.original_probes and not args.compile_only:
        for entry in json.loads((TESTS/'provenance/migrated-probes.json').read_text(encoding='utf-8'))['entries']:
            original=(TESTS/entry['original_path']).read_bytes().replace(b'\r\n',b'\n')
            if hashlib.sha256(original).hexdigest()!=entry['original_sha256_lf']:
                raise ValueError('Archived probe changed: '+entry['id'])
            if not (TESTS/entry['replacement']).is_file():
                raise ValueError('Missing maintained probe: '+entry['id'])
            if entry.get('preserve_invocation'):
                # A direct API port still needs the original data, dependencies
                # and command-line arguments. Do not turn it into a smoke test.
                if not entry.get('isolated'):
                    raise ValueError('Direct port must be isolated: '+entry['id'])
                ported[entry['id']] = entry['replacement']
                required[entry['id']] = entry.get('required_arguments', 0)
            elif not args.argument:
                migrated[entry['id']]=entry
            if entry.get('provides_helper'):
                if not entry.get('isolated'):
                    raise ValueError('A sourcepath helper needs an isolated implementation: '+entry['id'])
                maintained_helpers[entry['id']]=entry['replacement']
    shard,shards=map(int,args.shard.split('/'))
    eligible=[p for p in probes if args.compile_only or args.include_historical or p.get('tier')=='standalone']
    if not args.classpath and not args.compile_only and not args.include_historical:
        eligible=[p for p in eligible if not p['external_imports']]
    if args.suite == 'all':
        # Maintained replacements do not inherit an archived program's missing
        # campaign arguments or dependencies. Discover them in the complete run.
        eligible=[p for p in probes if p in eligible or p['id'] in migrated]
        eligible_ids={p['id'] for p in eligible}
        omitted=[p for p in probes if p['id'] not in eligible_ids and p['main']]
        for i,probe in enumerate(omitted):
            if i%shards != shard or not re.search(args.case,probe['id']):continue
            reason=('Requires explicit external test classpath: '+', '.join(probe['external_imports'])
                    if probe.get('tier')=='standalone' and probe['external_imports'] and not args.classpath
                    else 'Archived API/campaign-dependent program; requires its original arguments or a maintained migration')
            results.append({'name':probe['id'],'status':'NOT_RUN','reason':reason,'source':probe['path'],
                            'related_checks':probe.get('current_entrypoints',[]),
                            'coverage_note':probe.get('coverage_note'), 'external_imports':probe['external_imports']})
        save()
    chosen=[p for i,p in enumerate(eligible) if i%shards==shard and re.search(args.case,p['id'])]
    # Some historical helpers have conflicting class names. Keep their replacements
    # in the existing per-probe javac sandbox rather than adding them to the core path.
    isolated = {}
    for probe in chosen:
        entry = migrated.get(probe['id'])
        if entry and entry.get('isolated'):
            if probe['class'] != entry['class'] or not probe['main']:
                raise ValueError('Isolated migration requires the original main class: ' + probe['id'])
            isolated[probe['id']] = migrated.pop(probe['id'])['replacement']
    executed={r['main_class']:r.copy() for r in results if r.get('main_class')}
    for probe in chosen:
        entry=migrated.get(probe['id'])
        if entry is None:continue
        if not probe['main']:
            resource=entry['class'].replace('.','/')+'.class'
            compiled=False
            for path in [classes,*[Path(p) for p in args.classpath.split(os.pathsep) if p]]:
                if path.is_dir():
                    compiled |= (path/resource).is_file()
                elif path.is_file() and zipfile.is_zipfile(path):
                    with zipfile.ZipFile(path) as jar: compiled |= resource in jar.namelist()
            results.append({'name':probe['id'],'status':'PASS' if compiled else 'COMPILE_FAILED','mode':'helper-compile',
                            'migration':entry['replacement']})
            save()
            continue
        previous=executed.get(entry['class'])
        if previous is None:
            execute(probe['id'],entry['class'])
            results[-1]['migration']=entry['replacement']
            executed[entry['class']]=results[-1].copy()
        else:
            results.append({'name':probe['id'],'status':previous['status'],'mode':'migration-alias',
                            'checked_by':previous['name'],'log':previous['log'],'migration':entry['replacement']})
            print(probe['id']+': '+previous['status']+' (covered by '+previous['name']+')',flush=True)
        save()
    chosen=[p for p in chosen if p['id'] not in migrated]
    if not chosen:return
    helpers=output/'probe-helper-sources'
    helpers.mkdir(parents=True,exist_ok=True)
    seen_helpers=set()
    for probe in sorted(probes,key=lambda p:(not p.get('baseline_compiled',False),p['id'])):
        package,name=probe['class'].rsplit('.',1) if '.' in probe['class'] else ('',probe['class'])
        target=helpers/Path(*package.split('.'))/(name+'.java')
        if probe['class'] not in seen_helpers:
            target.parent.mkdir(parents=True,exist_ok=True)
            # An isolated probe may also be the library used by other probes.
            # Resolve that library even when running just a consumer by ID.
            # Original/compile-only campaigns still use archived helpers.
            shutil.copyfile(TESTS/maintained_helpers.get(probe['id'],probe['path']),target)
            seen_helpers.add(probe['class'])
    def compile_one(probe):
        directory=output/'probes'/probe['id']
        destination=directory/'classes'
        destination.mkdir(parents=True,exist_ok=True)
        source=TESTS/isolated.get(probe['id'], ported.get(probe['id'], probe['path']))
        command=[java('javac'),'-J-Duser.language=en','-J-Dfile.encoding=UTF-8','--release','17','-encoding','UTF-8','-cp',os.pathsep.join(x for x in [str(classes),args.classpath] if x),
                 '-sourcepath',str(helpers),'-d',str(destination),str(source)]
        with (directory/'compile.log').open('w',encoding='utf-8') as log:
            try:
                completed=subprocess.run(command,stdout=log,stderr=subprocess.STDOUT,timeout=60)
                return probe,destination,completed.returncode==0
            except subprocess.TimeoutExpired:return probe,destination,False
    with ThreadPoolExecutor(max_workers=min(4,os.cpu_count() or 1)) as executor:
        for probe,destination,compiled in executor.map(compile_one,chosen):
            if not compiled:
                results.append({'name':probe['id'],'status':'COMPILE_FAILED','log':str((destination.parent/'compile.log').relative_to(output))})
                save();print(probe['id']+': COMPILE_FAILED',flush=True)
                continue
            if args.compile_only:
                results.append({'name':probe['id'],'status':'PASS','mode':'compile-only'})
                save();print(probe['id']+': COMPILED',flush=True);continue
            if not probe['main']:
                results.append({'name':probe['id'],'status':'PASS','mode':'helper-compile'})
                save();continue
            if probe['id'] in isolated:
                # Maintained mains are self-contained. The archived campaign
                # may require inputs which the replacement constructs itself.
                execute(probe['id'],probe['class'],[],str(destination))
                results[-1]['migration'] = isolated[probe['id']]
                save()
                continue
            arguments = args.argument or probe.get('arguments') or []
            if len(arguments) < required.get(probe['id'], 0):
                results.append({'name': probe['id'], 'status': 'ARGUMENTS_REQUIRED', 'migration': ported[probe['id']]})
                save()
                continue
            if not arguments and probe['uses_arguments'] and probe['id'] not in ported:
                text=(TESTS/ported.get(probe['id'], probe['path'])).read_text(encoding='utf-8')
                if not re.search(r'\b(?:args|arguments|a)\.length\s*[><=!]',text):
                    results.append({'name':probe['id'],'status':'ARGUMENTS_REQUIRED','coverage':probe.get('equivalent'),'log':str((destination.parent/'compile.log').relative_to(output))})
                    save();print(probe['id']+': ARGUMENTS_REQUIRED',flush=True);continue
            execute(probe['id'],probe['class'],arguments,str(destination))
            if probe['id'] in ported:
                results[-1]['migration'] = ported[probe['id']]
                save()


if __name__=='__main__':
    import sys
    raise SystemExit(subprocess.call([sys.executable,str(TESTS/'run.py'),'--suite','probes',*sys.argv[1:]]))
