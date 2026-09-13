"""Run with PyYAML, jsonschema and openapi-spec-validator installed."""
from pathlib import Path
import yaml
from jsonschema import Draft202012Validator, RefResolver
from openapi_spec_validator import validate

for path in (Path('docs/foodfinder-proposed.openapi.yaml'), Path('docs/catalog-v1.openapi.yaml')):
    doc = yaml.safe_load(path.read_text())
    validate(doc)
    count = [0]
    def walk(node):
        if isinstance(node, dict):
            if 'schema' in node and 'examples' in node:
                validator = Draft202012Validator(node['schema'], resolver=RefResolver.from_schema(doc))
                for example in node['examples'].values():
                    if 'value' in example:
                        validator.validate(example['value'])
                        count[0] += 1
            for value in node.values(): walk(value)
        elif isinstance(node, list):
            for value in node: walk(value)
    walk(doc)
    print(f'{path}: valid OpenAPI; {count[0]} examples valid')

import json
actual_paths = ['/neighborhoods', '/restaurants/{restaurant_id}', '/locations/{location_id}/menu', '/offers/{offer_id}']
for i, endpoint in enumerate(actual_paths):
    fixture = Path(f'target/catalog-contract/{i}.json')
    if not fixture.exists():
        raise SystemExit('Run CatalogControllerTest first to produce actual HTTP responses')
    schema = doc['paths'][endpoint]['get']['responses']['200']['content']['application/json']['schema']
    Draft202012Validator(schema, resolver=RefResolver.from_schema(doc)).validate(json.loads(fixture.read_text()))
print('4 actual catalog HTTP responses validated against the active contract')

for file, endpoint, method in [('session', '/session', 'post'), ('preferences', '/me/preferences', 'put'), ('verified-offer', '/offers/{offer_id}', 'get')]:
    fixture = Path(f'target/personal-contract/{file}.json')
    if not fixture.exists():
        raise SystemExit('Run PersonalPersistenceTest and OfferEvidencePersistenceTest to produce persistent API fixtures')
    schema = doc['paths'][endpoint][method]['responses']['200']['content']['application/json']['schema']
    Draft202012Validator(schema, resolver=RefResolver.from_schema(doc)).validate(json.loads(fixture.read_text()))
print('3 persistent session/preferences/verified-offer responses validated against the active contract')
