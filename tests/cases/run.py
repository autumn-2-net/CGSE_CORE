"""Serialize portable corpus inputs without adding a Java JSON dependency."""
from pathlib import Path
import hashlib
import importlib.util
import json
import random
import re
import struct
import sys

BASE=Path(__file__).resolve().parent
if str(BASE.parent) not in sys.path:
    sys.path.append(str(BASE.parent))
import corpus_store


def case_manifest():
    return corpus_store.manifest(BASE.parent)


def load_case(record):
    """The canonical source and the index must agree, including explicit UNKNOWN."""
    case = corpus_store.load(BASE.parent, record['path'])
    if (case.get('expected') not in ('UNKNOWN', 'SAT', 'UNSAT')
            or case.get('expectation_conflict') or record.get('expectation_conflict')
            or any(case[k] != record[k] for k in ('id', 'kind', 'expected'))):
        raise ValueError('Inconsistent source label or identity in ' + record['path'])
    return case


def count_reference(record, required, evidence):
    """Return a separate boundary assertion. Never relabel the corpus input."""
    label = record['expected']
    if required not in ('SAT', 'UNSAT', 'UNKNOWN') or (label != 'UNKNOWN' and required != label):
        raise ValueError('Invalid or conflicting boundary for ' + record['id'])
    if required == label:
        return None
    # SAT requires an actual witness checked against the input rows. A new
    # negative assertion needs matching independent results on that exact input.
    if required == 'UNSAT':
        raw = corpus_store.raw(BASE.parent, record['path'])
        hashes = {hashlib.sha256(data).hexdigest() for data in (raw, raw.replace(b'\n', b'\r\n'))}
        replies = evidence.get('oracles', {})
        if (evidence.get('id') != record['id'] or evidence.get('sha256') not in hashes
                or evidence.get('expected') != label or evidence.get('truth') != required
                or any(reply.get('status') == 'SAT' for reply in replies.values())
                or sum(reply.get('status') == 'UNSAT' for reply in replies.values()) < 2):
            raise ValueError('Missing or contradictory independent evidence for ' + record['id'])
    return required


def execution_variant(source, entry, order):
    case = json.loads(source)
    stock = case['model']['stock']
    adjusted = {**stock, **entry.get('stock', {})}
    if case.get('expectation_conflict') or entry['expected'] not in ('SAT', 'UNSAT', 'UNKNOWN'):
        raise ValueError('Invalid execution reference for ' + case['id'])
    if adjusted != stock:
        # A different stock defines a new question with its own reference.
        case['model']['stock'] = adjusted
        case['expected'] = entry['expected']
    elif case['expected'] != entry['expected']:
        raise ValueError('Execution boundary would overwrite the label for ' + case['id'])
    case['id'] += '/' + entry['name'] + '/order=' + str(order)
    if order:
        random.Random(order).shuffle(case['model']['recipes'])
    return case


def count_model_order(records, order):
    """One deterministic corpus order, including its original coordinate mapping."""
    if order < 0:
        raise ValueError('Negative corpus order')
    rng = random.Random(20261009 + order)
    result = []
    for record in records:
        case = load_case(record)
        if order:
            model = case['model']
            old_ids = list(range(len(model['lower'])))
            rng.shuffle(old_ids)
            new_ids = {old: new for new, old in enumerate(old_ids)}
            for key in ['lower', 'upper']:
                model[key] = [model[key][old] for old in old_ids]
            for row in model['rows']:
                terms = [(str(new_ids[int(i)]), a) for i, a in row['terms'].items()]
                rng.shuffle(terms)
                row['terms'] = dict(terms)
            rng.shuffle(model['rows'])
            case['id'] += '/order=' + str(order)
        result.append(case)
    return result


def write_graphs(path,cases):
    with path.open('wb') as stream:
        def number(value):stream.write(struct.pack('>i',value))
        def long(value):stream.write(struct.pack('>q',int(value)))
        def boolean(value):stream.write(struct.pack('>?',bool(value)))
        def string(value):
            data=str(value).encode('utf-8');number(len(data));stream.write(data)
        def amounts(values):
            number(len(values))
            for key,amount in values.items():string(key);long(amount)
        number(len(cases))
        for case in cases:
            model=case['model'];string(case['id']);string(model['target']);long(model['amount']);string(case['expected']);amounts(model['stock'])
            external=model.get('external',[]);number(len(external))
            for key in external:string(key)
            boolean(model.get('preserve_seeds',False));boolean(model.get('force_craft',True))
            number(len(model['recipes']))
            for recipe in model['recipes']:
                string(recipe['id']);string(recipe.get('binding',recipe['id']))
                slots=recipe.get('slots',[{'key':key,'amount':amount} for key,amount in recipe.get('inputs',{}).items()]);number(len(slots))
                for slot in slots:
                    string(slot['key']);long(slot['amount']);number(slot.get('input_slot',-1));boolean(slot.get('configuration',False));boolean(slot.get('reusable',False))
                amounts(recipe['outputs'])


def write_models(path,cases):
    with path.open('wb') as stream:
        def number(value):stream.write(struct.pack('>i',value))
        def string(value):
            data=('' if value is None else str(value)).encode('utf-8');number(len(data));stream.write(data)
        number(len(cases))
        for case in cases:
            model=case['model'];string(case['id']);string(case['expected']);number(len(model['lower']))
            for low,high in zip(model['lower'],model['upper']):string(low);string(high)
            number(len(model['rows']))
            for row in model['rows']:
                string(row['upper']);number(len(row['terms']))
                for variable,coefficient in row['terms'].items():number(int(variable));string(coefficient)


def run(args,output,execute):
    manifest=case_manifest()
    shard,shards=map(int,args.shard.split('/'))
    spec=importlib.util.spec_from_file_location('fixture_helpers',BASE.parent/'regression/run.py')
    helpers=importlib.util.module_from_spec(spec);spec.loader.exec_module(helpers)
    kinds=['count-model'] if args.suite=='models' else ['graph','count-model']
    batches=[]
    for kind in kinds:
        selected=[c for c in manifest['cases'] if c['kind']==kind and re.search(args.case,c['id']+' '+ ' '.join(c['names']))]
        selected=[c for i,c in enumerate(selected) if i%shards==shard]
        batch_size=getattr(args,'corpus_batch_size',32)
        for offset in range(0,len(selected),batch_size):
            cases=[load_case(c) for c in selected[offset:offset+batch_size]]
            path=output/(kind+'-'+str(offset)+'.bin')
            if kind=='graph':
                write_graphs(path,cases)
                entry='CorpusRegression'
            else:
                write_models(path,cases);entry='CountModelRegression'
            arguments=[path,args.milliseconds,args.work]
            if kind=='count-model':arguments.extend([args.model_engine,str(args.model_trace).lower()])
            batches.append((kind+'-'+str(offset),'org.cgse.core.'+entry,arguments))
    if getattr(args,'jobs',1)==1:
        for batch in batches: execute(*batch)
    else:
        from concurrent.futures import ThreadPoolExecutor
        with ThreadPoolExecutor(max_workers=args.jobs) as pool:
            for _ in pool.map(lambda batch:execute(*batch),batches):pass


if __name__=='__main__':
    import subprocess,sys
    raise SystemExit(subprocess.call([sys.executable,str(BASE.parent/'run.py'),'--suite','corpus',*sys.argv[1:]]))
