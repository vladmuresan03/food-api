#!/usr/bin/env python3
"""Read-only public catalog audit. Candidates are provisional, never verified claims."""
import concurrent.futures,json,urllib.request,unicodedata,re
from pathlib import Path
from datetime import datetime,timezone
from decimal import Decimal
BASE='https://api.food.treloc.com'
OUT=Path(__file__).resolve().parents[1]/'docs/poc'
def request(path,body=None):
 headers={'User-Agent':'FoodFinder-POC-audit/1.0','Origin':'https://food.treloc.com','X-FF-Client':'1'}
 if body is not None: headers['Content-Type']='application/json'
 req=urllib.request.Request(BASE+path,headers=headers,data=None if body is None else json.dumps(body).encode())
 with urllib.request.urlopen(req,timeout=30) as response:return json.load(response)
def norm(s):return ''.join(c for c in unicodedata.normalize('NFKD',s.lower()) if not unicodedata.combining(c))
def collect(r):
 detail=request('/api/restaurants/'+r['key'])
 menu=request('/v1/locations/loc_'+r['key']+'/menu')
 return dict(restaurant=detail,menu=menu)
def main():
 OUT.mkdir(parents=True,exist_ok=True)
 restaurants=request('/api/restaurants?size=100')
 with concurrent.futures.ThreadPoolExecutor(max_workers=4) as pool:catalog=list(pool.map(collect,restaurants))
 rows=[];stats=[];candidates=[]
 nonmeal=r'bautur|drink|beverage|sos|sauce|garnitur|side|desert|dessert|extra|topping|vinuri|bere|beer|cocktail|coffee|cafea|sucuri'
 meal=r'pizza|paste|pasta|risotto|burger|meniur|main|fel principal|wok|noodle|ramen|salat|soup|supe|ciorb|carne|pui|porc|vita|peste|fish|grill|sandwich|shaorma'
 for entry in catalog:
  r=entry['restaurant'];menu=entry['menu'];loc=menu['location'];local=[]
  for section in menu['sections']:
   sn=norm(section['name'])
   kind='exclude_nonmeal' if re.search(nonmeal,sn) else 'meal_candidate' if re.search(meal,sn) else 'needs_classification'
   for o in section['offers']:
    price=o.get('price_lei')
    local.append(dict(**o,section=section['name'],provisional_class=kind,source_website=r.get('websiteUrl'),review_status='unverified'))
  rows.extend(local)
  eligible=[o for o in local if o['provisional_class']=='meal_candidate' and o.get('availability')=='available' and o.get('price_lei') and Decimal('15')<=Decimal(o['price_lei'])<=Decimal('70')]
  # Round robin sections, one occurrence per dish, up to 12 offers/location.
  groups={}
  for o in sorted(eligible,key=lambda x:(Decimal(x['price_lei']),x['offer_id'])):groups.setdefault(o['section'],[]).append(o)
  chosen=[];seen=set()
  while groups and len(chosen)<12:
   for key in list(groups):
    o=groups[key].pop(0)
    if not groups[key]:del groups[key]
    if o['dish_id'] not in seen:chosen.append(o);seen.add(o['dish_id'])
    if len(chosen)==12:break
  candidates.extend(chosen)
  stats.append(dict(name=r['name'],offers=len(local),meal_candidates=len(eligible),selected=len(chosen),missing_price=sum(o['price_lei'] is None for o in local),missing_portion=sum(o.get('portion_g') is None for o in local),missing_image=sum(o.get('image_url') is None for o in local),missing_includes=sum(not o.get('includes') for o in local),address=loc.get('address'),coordinates=loc.get('lat') is not None and loc.get('lng') is not None,neighborhood=loc.get('neighborhood_name'),freshness=menu.get('freshness'),sections=sorted(set(o['section'] for o in local))))
 checks=[]
 for budget in ['25.00','40.00','50.00']:
  first=request('/v1/recommendations',{'context':{'budget_lei':budget},'limit':3})
  ids=[o['offer_id'] for o in first['results']]
  second=request('/v1/recommendations',{'context':{'budget_lei':budget},'limit':3,'exclude_offer_ids':ids})
  assert all(Decimal(o['price_lei'])<=Decimal(budget) for o in first['results']+second['results'])
  assert not set(ids)&{o['offer_id'] for o in second['results']}
  details=[request('/v1/offers/'+i) for i in ids[:1]]
  checks.append(dict(budget=budget,first=first,second=second,detail=details))
 report=dict(captured_at=datetime.now(timezone.utc).isoformat(),source=BASE,restaurants=stats,public_offer_count=len(rows),unique_offer_count=len({o['offer_id'] for o in rows}),provisional_candidates=len(candidates),classes={k:sum(o['provisional_class']==k for o in rows) for k in ['exclude_nonmeal','meal_candidate','needs_classification']},checks=checks)
 for name,value in [('catalog-snapshot.json',catalog),('audit.json',report),('candidate-offers.json',candidates)]:
  (OUT/name).write_text(json.dumps(value,ensure_ascii=False,indent=2)+'\n')
 print(json.dumps({k:v for k,v in report.items() if k!='checks'},ensure_ascii=False,indent=2))
if __name__=='__main__':main()
